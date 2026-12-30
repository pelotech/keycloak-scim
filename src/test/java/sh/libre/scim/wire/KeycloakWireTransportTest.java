package sh.libre.scim.wire;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.WireMockServer;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import java.util.Map;
import java.util.concurrent.Semaphore;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.connections.httpclient.HttpClientProvider;

class KeycloakWireTransportTest {

    private static final WireTransport.Timeouts TIMEOUTS = new WireTransport.Timeouts(1000, 1000, 200);

    private WireMockServer server;
    private CloseableHttpClient client;
    private HttpClientProvider provider;

    @BeforeEach
    void setUp() {
        server = new WireMockServer(options().dynamicPort());
        server.start();
        client = HttpClients.createDefault();
        provider = mock(HttpClientProvider.class);
        when(provider.getHttpClient()).thenReturn(client);
        when(provider.getMaxConsumedResponseSize()).thenReturn(1000L);
    }

    @AfterEach
    void tearDown() throws Exception {
        client.close();
        server.stop();
        GlobalOpenTelemetry.resetForTest();
    }

    private KeycloakWireTransport transport(Map<String, String> headers, Semaphore permits) {
        return new KeycloakWireTransport(provider, server.baseUrl(), headers, permits);
    }

    @Test
    void sendsTheRequestAndReadsTheResponse() {
        server.stubFor(any(urlPathEqualTo("/Users")).willReturn(aResponse().withStatus(201)
            .withHeader("Content-Type", "application/scim+json").withBody("{\"id\":\"r1\"}")));

        var response = transport(Map.of("Authorization", "Bearer t"), new Semaphore(1))
            .send(new WireRequest(WireOp.CREATE, "/Users", "{\"userName\":\"alice\"}"), TIMEOUTS);

        assertThat(response).isEqualTo(new WireResponse(201, "{\"id\":\"r1\"}"));
        server.verify(postRequestedFor(urlEqualTo("/Users"))
            .withHeader("Authorization", equalTo("Bearer t"))
            .withHeader("Content-Type", equalTo("application/scim+json"))
            .withRequestBody(equalTo("{\"userName\":\"alice\"}")));
    }

    @Test
    void aConfiguredContentTypeReplacesTheDefault() {
        server.stubFor(any(urlPathEqualTo("/Users")).willReturn(aResponse().withStatus(201)));

        transport(Map.of("Content-Type", "application/json"), new Semaphore(1))
            .send(new WireRequest(WireOp.CREATE, "/Users", "{}"), TIMEOUTS);

        var request = server.getAllServeEvents().get(0).getRequest();
        assertThat(request.getHeaders().getHeader("Content-Type").values()).containsExactly("application/json");
    }

    @Test
    void aHeaderChangedAfterConstructionIsSentAndANullValueIsNot() {
        server.stubFor(any(urlPathEqualTo("/Users")).willReturn(aResponse().withStatus(201)));
        var headers = new java.util.HashMap<String, String>();
        headers.put("Authorization", "Bearer old");
        headers.put("Content-Type", null);
        var transport = transport(headers, new Semaphore(1));

        // A token refresh replaces the header in the same map.
        headers.put("Authorization", "Bearer new");
        transport.send(new WireRequest(WireOp.CREATE, "/Users", "{}"), TIMEOUTS);

        server.verify(postRequestedFor(urlEqualTo("/Users"))
            .withHeader("Authorization", equalTo("Bearer new"))
            .withHeader("Content-Type", equalTo("application/scim+json")));
    }

    @Test
    void anIfMatchVersionIsSentAsAHeaderAndNoneIsSentWithout() {
        server.stubFor(any(urlPathEqualTo("/Users/r1")).willReturn(aResponse().withStatus(200)));
        var transport = transport(Map.of(), new Semaphore(1));

        transport.send(new WireRequest(WireOp.REPLACE, "/Users/r1", "{}").ifMatch("W/\"3\""), TIMEOUTS);
        transport.send(new WireRequest(WireOp.REPLACE, "/Users/r1", "{}").ifMatch(null), TIMEOUTS);

        server.verify(1, putRequestedFor(urlEqualTo("/Users/r1")).withHeader("If-Match", equalTo("W/\"3\"")));
        server.verify(1, putRequestedFor(urlEqualTo("/Users/r1")).withoutHeader("If-Match"));
    }

    @Test
    void aResponseWithoutABodyHasANullBody() {
        server.stubFor(any(urlPathEqualTo("/Users/r1")).willReturn(aResponse().withStatus(204)));

        var response = transport(Map.of(), new Semaphore(1))
            .send(new WireRequest(WireOp.DELETE, "/Users/r1", null), TIMEOUTS);

        assertThat(response).isEqualTo(new WireResponse(204, null));
    }

    @Test
    void aSlowServerIsAReadTimeoutAndFreesTheSlot() {
        server.stubFor(any(urlPathEqualTo("/slow")).willReturn(aResponse().withStatus(200).withFixedDelay(1000)));
        server.stubFor(any(urlPathEqualTo("/fast")).willReturn(aResponse().withStatus(200)));
        var transport = transport(Map.of(), new Semaphore(1));

        var error = catchThrowableOfType(WireIOException.class, () -> transport.send(
            new WireRequest(WireOp.GET, "/slow", null), new WireTransport.Timeouts(1000, 100, 200)));

        assertThat(error.reason()).isEqualTo(WireIOException.Reason.READ_TIMEOUT);
        assertThat(transport.send(new WireRequest(WireOp.GET, "/fast", null), TIMEOUTS).status()).isEqualTo(200);
    }

    @Test
    void noFreeSlotFailsWithoutSending() {
        var error = catchThrowableOfType(WireIOException.class, () -> transport(Map.of(), new Semaphore(0))
            .send(new WireRequest(WireOp.GET, "/Users/r1", null), TIMEOUTS));

        assertThat(error.reason()).isEqualTo(WireIOException.Reason.POOL_TIMEOUT);
        server.verify(0, anyRequestedFor(com.github.tomakehurst.wiremock.client.WireMock.anyUrl()));
    }

    @Test
    void aBodyOverTheLimitFails() {
        server.stubFor(any(urlPathEqualTo("/Users")).willReturn(aResponse().withStatus(200).withBody("x".repeat(1001))));

        var error = catchThrowableOfType(WireIOException.class, () -> transport(Map.of(), new Semaphore(1))
            .send(new WireRequest(WireOp.LIST, "/Users", null), TIMEOUTS));

        assertThat(error.reason()).isEqualTo(WireIOException.Reason.TOO_LARGE);
    }

    @Test
    void theRequestCarriesTheCurrentTraceContext() {
        GlobalOpenTelemetry.resetForTest();
        GlobalOpenTelemetry.set(OpenTelemetry.propagating(
            ContextPropagators.create(W3CTraceContextPropagator.getInstance())));
        server.stubFor(any(urlPathEqualTo("/Users/r1")).willReturn(aResponse().withStatus(200)));
        var span = Span.wrap(SpanContext.create("0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331",
            TraceFlags.getSampled(), TraceState.getDefault()));

        try (var ignored = span.makeCurrent()) {
            transport(Map.of(), new Semaphore(1)).send(new WireRequest(WireOp.GET, "/Users/r1", null), TIMEOUTS);
        }

        server.verify(anyRequestedFor(urlEqualTo("/Users/r1")).withHeader("traceparent",
            matching("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01")));
    }
}
