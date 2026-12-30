package sh.libre.scim.wire;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.context.Context;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import org.apache.http.HttpEntity;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.Configurable;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.client.methods.RequestBuilder;
import org.apache.http.conn.ConnectTimeoutException;
import org.apache.http.conn.ConnectionPoolTimeoutException;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.keycloak.connections.httpclient.HttpClientProvider;
import org.keycloak.models.KeycloakSession;

import sh.libre.scim.config.NodeSettings;

/**
 * Sends SCIM requests with Keycloak's HTTP client, so they follow Keycloak's
 * truststore, client keystore, proxy mappings, and pool settings.
 *
 * <p>Keycloak owns the client and shares it with its other outbound calls.
 * This class never closes it. A semaphore caps the open SCIM requests on
 * this node (node option {@code http-max-concurrent}, default 32), so a slow SCIM
 * server cannot take the whole pool. The cap also bounds memory: each
 * body is read up to Keycloak's response size limit.
 */
public final class KeycloakWireTransport implements WireTransport {

    private static volatile Semaphore sharedPermits;
    private static final String SCIM_JSON = "application/scim+json";

    private final CloseableHttpClient client;
    private final long maxBodyBytes;
    private final String baseUrl;
    private final Map<String, String> headers;
    private final Semaphore permits;

    /**
     * @param baseUrl the component's endpoint
     * @param headers headers for every request, for example auth and
     *     Content-Type. Without a Content-Type, requests send
     *     {@code application/scim+json}. The transport reads this map on
     *     each request, so a change to it applies to the next request. A null
     *     value sends no header.
     */
    public KeycloakWireTransport(KeycloakSession session, String baseUrl, Map<String, String> headers) {
        this(session.getProvider(HttpClientProvider.class), baseUrl, headers, sharedPermits());
    }

    /** The node's permits. The first call builds them; it throws before the node settings are loaded. */
    private static Semaphore sharedPermits() {
        var local = sharedPermits;
        if (local != null) {
            return local;
        }
        synchronized (KeycloakWireTransport.class) {
            if (sharedPermits == null) {
                sharedPermits = new Semaphore(NodeSettings.require().httpMaxConcurrent(), true);
            }
            return sharedPermits;
        }
    }

    KeycloakWireTransport(HttpClientProvider provider, String baseUrl, Map<String, String> headers,
            Semaphore permits) {
        this.client = provider.getHttpClient();
        this.maxBodyBytes = provider.getMaxConsumedResponseSize();
        this.baseUrl = baseUrl;
        // Not a copy: the caller replaces the auth header when it re-mints a token.
        this.headers = headers;
        this.permits = permits;
    }

    @Override
    public WireResponse send(WireRequest request, Timeouts timeouts) {
        acquire(timeouts.leaseMillis());
        try {
            return execute(build(request, timeouts));
        } finally {
            permits.release();
        }
    }

    private void acquire(int leaseMillis) {
        try {
            if (!permits.tryAcquire(leaseMillis, TimeUnit.MILLISECONDS)) {
                throw new WireIOException(WireIOException.Reason.POOL_TIMEOUT,
                    "all SCIM request slots are busy (node option " + NodeSettings.HTTP_MAX_CONCURRENT + ")", null);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WireIOException(WireIOException.Reason.OTHER, "interrupted while waiting for a slot", e);
        }
    }

    private HttpUriRequest build(WireRequest request, Timeouts timeouts) {
        // Start from the client's defaults, so only the timeouts change.
        var config = client instanceof Configurable c && c.getConfig() != null
            ? RequestConfig.copy(c.getConfig()) : RequestConfig.custom();
        var builder = RequestBuilder.create(request.op().method())
            .setUri(baseUrl + request.path())
            .setConfig(config
                .setConnectTimeout(timeouts.connectMillis())
                .setSocketTimeout(timeouts.socketMillis())
                .setConnectionRequestTimeout(timeouts.leaseMillis())
                .build())
            .setHeader("Content-Type", SCIM_JSON);
        headers.forEach((name, value) -> {
            if (value != null) {
                builder.setHeader(name, value);
            }
        });
        if (request.ifMatch() != null) {
            builder.setHeader("If-Match", request.ifMatch());
        }
        if (request.body() != null) {
            builder.setEntity(new StringEntity(request.body(), StandardCharsets.UTF_8));
        }
        GlobalOpenTelemetry.getPropagators().getTextMapPropagator()
            .inject(Context.current(), builder, (b, key, value) -> b.setHeader(key, value));
        return builder.build();
    }

    private WireResponse execute(HttpUriRequest request) {
        try (var response = client.execute(request)) {
            var retryAfter = response.getFirstHeader("Retry-After");
            return new WireResponse(response.getStatusLine().getStatusCode(), read(response.getEntity()),
                retryAfter == null ? null : WireResponse.parseRetryAfter(retryAfter.getValue(), Instant.now()));
        } catch (ConnectionPoolTimeoutException e) {
            throw new WireIOException(WireIOException.Reason.POOL_TIMEOUT, e.getMessage(), e);
        } catch (ConnectTimeoutException e) {
            throw new WireIOException(WireIOException.Reason.CONNECT_TIMEOUT, e.getMessage(), e);
        } catch (SocketTimeoutException e) {
            throw new WireIOException(WireIOException.Reason.READ_TIMEOUT, e.getMessage(), e);
        } catch (UnknownHostException e) {
            throw new WireIOException(WireIOException.Reason.UNKNOWN_HOST, e.getMessage(), e);
        } catch (SSLException e) {
            throw new WireIOException(WireIOException.Reason.TLS, e.getMessage(), e);
        } catch (IOException e) {
            throw new WireIOException(WireIOException.Reason.OTHER, e.getMessage(), e);
        }
    }

    private String read(HttpEntity entity) throws IOException {
        if (entity == null) {
            return null;
        }
        try (InputStream in = entity.getContent()) {
            byte[] bytes = in.readNBytes((int) Math.min(maxBodyBytes + 1, Integer.MAX_VALUE - 8));
            if (bytes.length > maxBodyBytes) {
                throw new WireIOException(WireIOException.Reason.TOO_LARGE,
                    "the response body is larger than " + maxBodyBytes + " bytes", null);
            }
            // JSON is UTF-8 unless the response says otherwise (RFC 8259).
            ContentType type = ContentType.get(entity);
            Charset charset = type == null ? null : type.getCharset();
            return new String(bytes, charset == null ? StandardCharsets.UTF_8 : charset);
        }
    }
}
