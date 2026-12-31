package sh.libre.scim.integration;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;

/**
 * A real SCIM server for the tests: scim2-server (Apache-2.0), which checks
 * each request against RFC 7643 and RFC 7644. It makes one tenant, with its
 * own resources, for each URL prefix, so a test that uses a new prefix starts
 * with an empty server.
 */
final class Scim2Server implements AutoCloseable {

    static final String TOKEN = "conformance-token";
    private static final String IMAGE = "ghcr.io/python-scim/scim2-server:0.11.0";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private final String alias;
    private final GenericContainer<?> container;

    Scim2Server(Network network, String alias) {
        this.alias = alias;
        container = new GenericContainer<>(IMAGE)
            .withNetwork(network)
            .withNetworkAliases(alias)
            .withExposedPorts(8080)
            .withCommand("--port", "8080", "--bearer-token", TOKEN, "--dynamic-tenants")
            .waitingFor(Wait.forListeningPort());
        container.start();
    }

    /** The URL of a tenant, as Keycloak reaches it on the test network. */
    String endpoint(String tenant) {
        return "http://" + alias + ":8080/" + tenant;
    }

    HttpResponse<String> request(String method, String tenant, String path, String body) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://" + container.getHost() + ":"
                + container.getMappedPort(8080) + "/" + tenant + path))
            .header("Authorization", "Bearer " + TOKEN)
            .header("Content-Type", "application/scim+json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The resources of a type that match a filter. */
    List<JsonNode> find(String tenant, String type, String filter) throws Exception {
        var response = request("GET", tenant,
            "/" + type + "?count=1000&filter=" + URLEncoder.encode(filter, StandardCharsets.UTF_8), null);
        assertEquals(200, response.statusCode(), "server list: " + response.body());
        var found = new ArrayList<JsonNode>();
        JSON.readTree(response.body()).path("Resources").forEach(found::add);
        return found;
    }

    /** All resources of a type. */
    List<JsonNode> all(String tenant, String type) throws Exception {
        var response = request("GET", tenant, "/" + type + "?count=1000", null);
        assertEquals(200, response.statusCode(), "server list: " + response.body());
        var found = new ArrayList<JsonNode>();
        JSON.readTree(response.body()).path("Resources").forEach(found::add);
        return found;
    }

    JsonNode awaitOne(String tenant, String type, String filter) {
        var holder = new JsonNode[1];
        await().atMost(30, SECONDS).untilAsserted(() -> {
            var found = find(tenant, type, filter);
            assertEquals(1, found.size(), "server " + type + " for " + filter + ": " + found);
            holder[0] = found.get(0);
        });
        return holder[0];
    }

    @Override
    public void close() {
        container.stop();
    }
}
