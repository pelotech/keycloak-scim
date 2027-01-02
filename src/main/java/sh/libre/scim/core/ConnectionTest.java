package sh.libre.scim.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.representations.idm.ComponentRepresentation;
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
 * @param checked the requests that the test sent, in order
 * @param overridden the setting keys that the request body replaced for this test; empty for the saved settings
 */
public record ConnectionTest(boolean ok, String endpoint, String problem, int status, String detail,
                             long millis, Map<String, Object> serviceProviderConfig, List<String> checked,
                             List<String> overridden) {

    static final String SPC_REQUEST = "GET /ServiceProviderConfig";
    static final String USERS_REQUEST = "GET /Users?startIndex=1&count=1";
    /** The suffix of the component id that a test with unsaved settings uses, so it shares no cache entry. */
    static final String TEST_ID_SUFFIX = "~test";
    /** The settings that name where the credentials go. */
    static final List<String> TARGET_KEYS = List.of(ScimSettings.ENDPOINT, ScimSettings.AUTH_OAUTH_TOKEN_URL,
        ScimSettings.AUTH_OAUTH_ISSUER_URL);
    static final List<String> SECRET_KEYS = List.of(ScimSettings.AUTH_BASIC_PASSWORD, ScimSettings.AUTH_BEARER_TOKEN,
        ScimSettings.AUTH_OAUTH_CLIENT_SECRET);

    static final String SPC_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig";
    /** The longest server body that the result repeats. */
    static final int MAX_BODY = 300;

    /** Tests the saved settings. */
    public static ConnectionTest run(ComponentModel model, KeycloakSession session) {
        return run(model, session, Map.of());
    }

    /**
     * Tests the settings of a component save, before Keycloak stores them. The
     * test uses a copy with its own id, so it shares no cache with the live
     * component.
     */
    public static ConnectionTest runBeforeSave(ComponentModel model, KeycloakSession session) {
        var copy = new ComponentModel(model);
        copy.setId(model.getId() + TEST_ID_SUFFIX);
        copy.setConfig(new MultivaluedHashMap<>(model.getConfig()));
        try {
            return run(copy, session);
        } finally {
            OAuthClientCredentialsTokenSource.invalidate(copy.getId());
        }
    }

    /**
     * Sends {@code GET /ServiceProviderConfig}, and then, for a component that
     * sends users, {@code GET /Users?count=1}. A failure is the result, never
     * an exception.
     *
     * @param overrides setting keys and values that replace the saved ones for this test only. A
     *     value of {@code **********} (the admin API's mask for a secret) keeps the saved secret. A
     *     null value removes the setting.
     * @throws IllegalArgumentException if the overrides change a URL that receives the credentials,
     *     and do not give a saved secret again
     */
    public static ConnectionTest run(ComponentModel saved, KeycloakSession session, Map<String, String> overrides) {
        long start = System.nanoTime();
        var model = withOverrides(saved, overrides);
        var overridden = new ArrayList<>(new TreeSet<>(overrides.keySet()));
        var checked = new ArrayList<String>();
        ConnectionTest result;
        String endpoint = null;
        try {
            endpoint = ScimSettings.of(model).endpoint();
            var client = ScimClient.forInteractive(model, session);
            checked.add(SPC_REQUEST);
            result = classify(endpoint, client.readServiceProviderConfig());
            if (result.ok() && ScimSettings.of(model).usersEnabled()) {
                checked.add(USERS_REQUEST);
                var users = classifyUsers(endpoint, client.readOneUser());
                if (users != null) {
                    result = users.withConfig(result.serviceProviderConfig());
                }
            }
        } catch (WireIOException e) {
            result = transportFailure(endpoint, e);
        } catch (OAuthClientCredentialsTokenSource.TokenEndpointException e) {
            result = fail(endpoint, "auth", e.status,
                "The OAuth token request failed: " + e.getMessage() + ". Check the token URL, the client ID and "
                    + "the client secret.");
        } catch (RuntimeException e) {
            result = fail(endpoint, "config", 0, "The plugin cannot send the request: " + e.getMessage());
        }
        finally {
            if (!overrides.isEmpty()) {
                OAuthClientCredentialsTokenSource.invalidate(model.getId());
            }
        }
        return result.with((System.nanoTime() - start) / 1_000_000L, checked, overridden);
    }

    // package-private for tests
    static ComponentModel withOverrides(ComponentModel saved, Map<String, String> overrides) {
        if (overrides.isEmpty()) {
            return saved;
        }
        var model = new ComponentModel(saved);
        model.setId(saved.getId() + TEST_ID_SUFFIX);
        model.setConfig(new MultivaluedHashMap<>(saved.getConfig()));
        // A saved secret must never go to a host that the saved settings do not name.
        boolean newTarget = TARGET_KEYS.stream().anyMatch(key -> overrides.containsKey(key)
            && !java.util.Objects.equals(overrides.get(key), saved.getConfig().getFirst(key)));
        overrides.forEach((key, value) -> {
            if (value == null) {
                model.getConfig().remove(key);
            } else if (!ComponentRepresentation.SECRET_VALUE.equals(value)) {
                model.getConfig().putSingle(key, value);
            }
        });
        if (newTarget) {
            for (String secret : SECRET_KEYS) {
                String given = overrides.get(secret);
                if (saved.getConfig().getFirst(secret) != null
                        && (given == null || ComponentRepresentation.SECRET_VALUE.equals(given))) {
                    throw new IllegalArgumentException("the test sends the credentials to a new URL, so give "
                        + secret + " again in the body");
                }
            }
        }
        return model;
    }

    /** @return null when the user read is fine, else the failure */
    // package-private for tests
    static ConnectionTest classifyUsers(String endpoint, WireResult<?> result) {
        int status = result.status();
        if (status == 401 || status == 403) {
            return fail(endpoint, "auth", status, "The server answers /ServiceProviderConfig, but refuses "
                + USERS_REQUEST + " (HTTP " + status + "). Check the roles or scopes of the credentials."
                + body(result));
        }
        if (status == 404) {
            return fail(endpoint, "url", status, "The server has no /Users under " + endpoint + " (HTTP 404)."
                + body(result));
        }
        if (result instanceof WireResult.Invalid<?> invalid) {
            return fail(endpoint, "content", status, "The answer to " + USERS_REQUEST + " is not a list."
                + snippet(invalid.body()));
        }
        if (!result.isOk()) {
            return fail(endpoint, "server", status, "The server answered HTTP " + status + " to " + USERS_REQUEST
                + "." + body(result));
        }
        return null;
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
            0, capabilities.fields(), null, null);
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
        return new ConnectionTest(false, endpoint, problem, status, detail, 0, null, null, null);
    }

    private ConnectionTest with(long ms, List<String> checkedRequests, List<String> overriddenKeys) {
        return new ConnectionTest(ok, endpoint, problem, status, detail, ms, serviceProviderConfig, checkedRequests,
            overriddenKeys);
    }

    private ConnectionTest withConfig(Map<String, Object> fields) {
        return new ConnectionTest(ok, endpoint, problem, status, detail, millis, fields, checked, overridden);
    }
}
