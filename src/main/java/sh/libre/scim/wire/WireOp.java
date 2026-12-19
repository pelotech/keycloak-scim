package sh.libre.scim.wire;

import java.util.Set;

/**
 * A SCIM operation: its HTTP method and the statuses that mean success.
 * The statuses are the SCIM SDK's ({@code isExpectedResponseCode} in
 * scim-sdk-client 1.35.0), so a move to this layer does not change what
 * counts as success.
 */
public enum WireOp {
    CREATE("POST", 201),
    REPLACE("PUT", 200),
    PATCH("PATCH", 200, 204),
    DELETE("DELETE", 204),
    GET("GET", 200),
    LIST("GET", 200),
    BULK("POST", 200);

    private final String method;
    private final Set<Integer> expected;

    WireOp(String method, Integer... expected) {
        this.method = method;
        this.expected = Set.of(expected);
    }

    public String method() {
        return method;
    }

    public boolean expects(int status) {
        return expected.contains(status);
    }
}
