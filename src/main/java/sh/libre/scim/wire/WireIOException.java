package sh.libre.scim.wire;

/** A request that got no usable response. */
public class WireIOException extends RuntimeException {

    public enum Reason {
        CONNECT_TIMEOUT,
        READ_TIMEOUT,
        /** No free request slot or pooled connection within the lease wait. */
        POOL_TIMEOUT,
        UNKNOWN_HOST,
        TLS,
        /** The body was larger than the limit. A retry does not help. */
        TOO_LARGE,
        OTHER
    }

    private final Reason reason;

    public WireIOException(Reason reason, String message, Throwable cause) {
        super(reason + ": " + message, cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
