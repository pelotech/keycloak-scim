package sh.libre.scim.core;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;

import sh.libre.scim.outbox.OutboxSender;

/**
 * The plugin's meters, on Micrometer's global registry.
 *
 * <p>With {@code metrics-enabled=true}, Keycloak adds its Prometheus registry
 * to the global registry, and the meters show on {@code /metrics} on the
 * management port. With metrics off, the global registry has no child
 * registry, and a meter call does almost nothing.
 *
 * <p>Tags never hold user IDs, group IDs, URLs, or status codes. So the
 * number of series stays bounded.
 */
public final class ScimMetrics {

    private static final AtomicBoolean REGISTERED = new AtomicBoolean();

    private ScimMetrics() {}

    /** Registers the gauges and the counters. Only the first call registers them. */
    public static void register() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        var registry = Metrics.globalRegistry;
        // A running role refresh counts, so a wait for zero does not start a sync that its lease refuses.
        Gauge.builder("keycloak.scim.async.pending",
                () -> RoleRefreshScheduler.runningRefreshes() + OutboxSender.pendingRows())
            .description("Outbox rows that wait to be sent now, and the role refreshes that run on this node")
            .register(registry);
        // From the database, for all components, so each node shows the same values. One query each 5 s at most.
        Gauge.builder("keycloak.scim.outbox.rows", () -> OutboxSender.counts().ready())
            .description("Outbox rows of all components, by state")
            .tag("state", "ready")
            .register(registry);
        Gauge.builder("keycloak.scim.outbox.rows", () -> OutboxSender.counts().failed())
            .description("Outbox rows of all components, by state")
            .tag("state", "failed")
            .register(registry);
        Gauge.builder("keycloak.scim.outbox.oldest.age", () -> {
                Long oldest = OutboxSender.counts().oldestCreatedAt();
                return oldest == null ? 0 : Math.max(0, System.currentTimeMillis() - oldest) / 1000.0;
            })
            .description("Age of the oldest ready outbox row, or 0 when there is none")
            .baseUnit("seconds")
            .register(registry);
    }

    /** Records one SCIM operation, with its retries. */
    static void recordRequest(String realm, String component, String resource, String operation,
                              String outcome, long nanos) {
        Timer.builder("keycloak.scim.requests")
            .description("SCIM operations sent to the SCIM server, with their retries")
            .tags("realm", realm, "component", component, "resource", resource,
                "operation", operation, "outcome", outcome)
            .register(Metrics.globalRegistry)
            .record(nanos, TimeUnit.NANOSECONDS);
    }

    /** Counts one replace that got 412, because the resource changed on the server. */
    static void recordConflict(String realm, String component, String resource) {
        Counter.builder("keycloak.scim.conflicts")
            .description("Replaces that got 412 because the resource changed on the SCIM server")
            .tags("realm", realm, "component", component, "resource", resource)
            .register(Metrics.globalRegistry)
            .increment();
    }

    /** Counts one operation of a /Bulk response, by the status of that operation. */
    static void recordBulkOperation(String realm, String component, String resource, String operation,
                                    String outcome) {
        Counter.builder("keycloak.scim.bulk.operations")
            .description("Operations in the /Bulk responses of the SCIM server, by the result of each one")
            .tags("realm", realm, "component", component, "resource", resource,
                "operation", operation, "outcome", outcome)
            .register(Metrics.globalRegistry)
            .increment();
    }

    // One value per realm, component, resource and kind. The map keeps the
    // gauges' values reachable; it grows only with the components.
    private static final ConcurrentHashMap<String, AtomicInteger> DRIFT = new ConcurrentHashMap<>();

    /** Sets the drift gauges from the last complete drift check of a component on this node. */
    static void recordDrift(String realm, String component, DriftCheck.Report report) {
        recordDrift(realm, component, "User", report.users());
        recordDrift(realm, component, "Group", report.groups());
    }

    private static void recordDrift(String realm, String component, String resource, DriftCheck.Part part) {
        if (part == null) {
            return;
        }
        drift(realm, component, resource, "unmapped").set(part.unmapped());
        drift(realm, component, resource, "gone").set(part.gone());
        if (part.membersDiffer() != null) {
            drift(realm, component, resource, "members_differ").set(part.membersDiffer());
        }
    }

    private static AtomicInteger drift(String realm, String component, String resource, String kind) {
        return DRIFT.computeIfAbsent(String.join("\u0000", realm, component, resource, kind), key -> {
            var value = new AtomicInteger();
            Gauge.builder("keycloak.scim.drift.resources", value, AtomicInteger::get)
                .description("Resources that the last drift check on this node found out of step, by kind")
                .tags("realm", realm, "component", component, "resource", resource, "kind", kind)
                .register(Metrics.globalRegistry);
            return value;
        });
    }

    /** The outcome tag for an HTTP status. */
    static String outcome(int status) {
        if (status >= 200 && status < 300) {
            return "success";
        }
        return status >= 500 ? "server_error" : "client_error";
    }
}
