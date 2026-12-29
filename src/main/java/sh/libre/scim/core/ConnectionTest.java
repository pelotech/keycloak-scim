package sh.libre.scim.core;

import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import sh.libre.scim.config.NodeSettings;
import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.wire.WireIOException;
import sh.libre.scim.wire.WireResult;

/**
 * The result of one test request to the SCIM server's
 * {@code /ServiceProviderConfig}, for the admin test-connection route.
 *
 * @param ok true when the server answered with a ServiceProviderConfig document
 * @param endpoint the component's endpoint URL
 * @param problem what failed: {@code config}, {@code url}, {@code connect}, {@code tls},
 *     {@code timeout}, {@code auth}, {@code server} or {@code content}; null when ok
 * @param status the HTTP status, or 0 when no response came
 * @param detail text for a person: what failed and what to check
 * @param millis how long the test took
 * @param serviceProviderConfig the fields that the plugin reads from the document, when ok
 */
public record ConnectionTest(boolean ok, String endpoint, String problem, int status, String detail,
                             long millis, Map<String, Object> serviceProviderConfig) {

    static final String SPC_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig";
    /** The longest server body that the result repeats. */
    static final int MAX_BODY = 300;

    /** Sends one request. A failure is the result, never an exception. */
    public static ConnectionTest run(ComponentModel model, KeycloakSession session) {
        long start = System.nanoTime();
        String endpoint = ScimSettings.of(model).endpoint();
        ConnectionTest result;
        try {
            result = classify(endpoint, ScimClient.forInteractive(model, session).readServiceProviderConfig());
        } catch (WireIOException e) {
            result = transportFailure(endpoint, e);
        } catch (OAuthClientCredentialsTokenSource.TokenEndpointException e) {
            result = fail(endpoint, "auth", e.status,
                "The OAuth token request failed: " + e.getMessage() + ". Check the token URL, the client ID and "
                    + "the client secret.");
        } catch (RuntimeException e) {
            result = fail(endpoint, "config", 0, "The plugin cannot send the request: " + e.getMessage());
        }
        return result.withMillis((System.nanoTime() - start) / 1_000_000L);
    }

    // package-private for tests
    static ConnectionTest classify(String endpoint, WireResult<ObjectNode> result) {
        int status = result.status();
        if (status == 401 || status == 403) {
            return fail(endpoint, "auth", status, "The server refused the credentials (HTTP " + status
                + "). Check the auth method and its secret." + body(result));
        }
        if (status == 404) {
            return fail(endpoint, "url", status, "The server has no /ServiceProviderConfig under " + endpoint
                + " (HTTP 404). Check that the endpoint URL is the SCIM base URL." + body(result));
        }
        if (result instanceof WireResult.Invalid<?> invalid) {
            return fail(endpoint, "content", status, "The answer is not JSON. A proxy or a login page may answer "
                + "instead of the SCIM server. Check the endpoint URL." + snippet(invalid.body()));
        }
        if (!result.isOk()) {
            return fail(endpoint, "server", status, "The server answered HTTP " + status + "." + body(result));
        }
        ObjectNode document = result.resource();
        if (document == null || !hasSchema(document)) {
            return fail(endpoint, "content", status, "The answer is JSON, but not a ServiceProviderConfig document. "
                + "Check the endpoint URL.");
        }
        var capabilities = ServerCapabilities.parse(document, NodeSettings.ignoredServiceProviderConfigFields());
        return new ConnectionTest(true, endpoint, null, status, "The server answered with its ServiceProviderConfig.",
            0, capabilities.fields());
    }

    // package-private for tests
    static ConnectionTest transportFailure(String endpoint, WireIOException e) {
        return switch (e.reason()) {
            case UNKNOWN_HOST -> fail(endpoint, "url", 0, "The host name does not resolve: " + e.getMessage());
            case TLS -> fail(endpoint, "tls", 0, "The TLS handshake failed. Check the server certificate and "
                + "Keycloak's truststore: " + e.getMessage());
            case CONNECT_TIMEOUT, OTHER -> fail(endpoint, "connect", 0, "No connection to the server. Check the host, "
                + "the port, and the network: " + e.getMessage());
            case READ_TIMEOUT -> fail(endpoint, "timeout", 0, "The server did not answer in time: " + e.getMessage());
            case POOL_TIMEOUT -> fail(endpoint, "connect", 0, "All SCIM request slots on this node are busy. "
                + "Try again later: " + e.getMessage());
            case TOO_LARGE -> fail(endpoint, "content", 0, "The answer is too large: " + e.getMessage());
        };
    }

    private static boolean hasSchema(JsonNode document) {
        for (JsonNode schema : document.path("schemas")) {
            if (SPC_SCHEMA.equals(schema.asText())) {
                return true;
            }
        }
        return false;
    }

    private static String body(WireResult<?> result) {
        return result instanceof WireResult.Rejected<?> r ? snippet(r.body()) : "";
    }

    private static String snippet(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        String b = body.strip();
        return " The server said: " + (b.length() > MAX_BODY ? b.substring(0, MAX_BODY) + "..." : b);
    }

    private static ConnectionTest fail(String endpoint, String problem, int status, String detail) {
        return new ConnectionTest(false, endpoint, problem, status, detail, 0, null);
    }

    private ConnectionTest withMillis(long ms) {
        return new ConnectionTest(ok, endpoint, problem, status, detail, ms, serviceProviderConfig);
    }
}
