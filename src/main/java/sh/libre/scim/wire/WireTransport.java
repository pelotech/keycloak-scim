package sh.libre.scim.wire;

/** Sends a {@link WireRequest}. Retries are the caller's work. */
public interface WireTransport {

    /**
     * @throws WireIOException if no response was read
     */
    WireResponse send(WireRequest request, Timeouts timeouts);

    /**
     * @param connectMillis the limit for each TCP connect
     * @param socketMillis the limit for each read
     * @param leaseMillis the limit to wait for a free request slot or pooled connection
     */
    record Timeouts(int connectMillis, int socketMillis, int leaseMillis) {}
}
