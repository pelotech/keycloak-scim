package sh.libre.scim.config;

import java.util.List;
import java.util.StringJoiner;
import java.util.function.UnaryOperator;

import org.jboss.logging.Logger;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.provider.ProviderConfigurationBuilder;

/**
 * The settings of this Keycloak node. They are options of the SPI
 * {@code events-listener}, provider {@code scim}, for example
 * {@code spi-events-listener-scim-dispatch-threads}. The event listener
 * factory reads them once, in {@code init}. The old {@code -D} properties
 * still work, with a WARN.
 */
public record NodeSettings(int dispatchThreads, int dispatchQueueCapacity, int dispatchBlockWarnSeconds,
        int httpMaxConcurrent, int roleRefreshDelaySeconds, int bulkDrainSize, int shutdownDrainSeconds,
        String summary) {

    public static final String DISPATCH_THREADS = "dispatch-threads";
    public static final String DISPATCH_QUEUE_CAPACITY = "dispatch-queue-capacity";
    public static final String DISPATCH_BLOCK_WARN_SECONDS = "dispatch-block-warn-seconds";
    public static final String HTTP_MAX_CONCURRENT = "http-max-concurrent";
    public static final String ROLE_REFRESH_DELAY_SECONDS = "role-refresh-delay-seconds";
    public static final String BULK_DRAIN_SIZE = "bulk-drain-size";
    public static final String SHUTDOWN_DRAIN_SECONDS = "shutdown-drain-seconds";
    // Off: on 26.0.8 Keycloak stops its caches before it closes the plugin, so a drain sends almost nothing.
    static final int DEFAULT_SHUTDOWN_DRAIN_SECONDS = 0;
    /** The old bulk batch size. It is now the default of the component setting users-bulk-batch-size. */
    public static final String OLD_BULK_BATCH_SIZE = "scim.dispatch.bulkBatchSize";
    // The same as the default users-bulk-batch-size: a burst then spreads over all lane threads.
    static final int DEFAULT_BULK_DRAIN_SIZE = 20;

    private static final Logger LOGGER = Logger.getLogger(NodeSettings.class);
    private static final String OPTION_PREFIX = "spi-events-listener-scim-";

    private static volatile NodeSettings current;

    /** Makes these the settings of this node. The event listener factory calls it in init. */
    public static void install(NodeSettings settings) {
        current = settings;
    }

    /** The settings of this node. Throws before the event listener factory has run init. */
    public static NodeSettings require() {
        var settings = current;
        if (settings == null) {
            throw new IllegalStateException(
                "The SCIM node settings are not loaded: the scim event listener factory has not run init");
        }
        return settings;
    }

    /** The options, for {@code getConfigMetadata()}. */
    public static List<ProviderConfigProperty> metadata() {
        return ProviderConfigurationBuilder.create()
            .property().name(DISPATCH_THREADS).type("int").defaultValue(8)
            .helpText("Worker threads of the SCIM dispatch pool and of the bulk lane.").add()
            .property().name(DISPATCH_QUEUE_CAPACITY).type("int").defaultValue(256)
            .helpText("Tasks that wait in each SCIM queue. A full queue blocks the producer.").add()
            .property().name(DISPATCH_BLOCK_WARN_SECONDS).type("int").defaultValue(10)
            .helpText("Seconds a producer waits on a full queue before each WARN.").add()
            .property().name(HTTP_MAX_CONCURRENT).type("int").defaultValue(32)
            .helpText("Open SCIM requests on this node, for all components.").add()
            .property().name(ROLE_REFRESH_DELAY_SECONDS).type("int").defaultValue(60)
            .helpText("Seconds between a role change and the role refresh it causes.").add()
            .property().name(BULK_DRAIN_SIZE).type("int").defaultValue(DEFAULT_BULK_DRAIN_SIZE)
            .helpText("Operations the bulk lane takes from its queue at once. Not more than "
                + DISPATCH_QUEUE_CAPACITY + ".").add()
            .property().name(SHUTDOWN_DRAIN_SECONDS).type("int").defaultValue(DEFAULT_SHUTDOWN_DRAIN_SECONDS)
            .helpText("Seconds a stopping node waits for its SCIM queues to empty. Default 0: off. "
                + "Keycloak can stop its caches first, and then the queued tasks fail.").add()
            .build();
    }

    /**
     * Reads the settings: the option, then the old {@code -D} property, then
     * the default. Throws {@link IllegalArgumentException} on a value that is
     * not a whole number greater than zero, and when {@code bulk-drain-size}
     * is larger than {@code dispatch-queue-capacity}.
     *
     * @param option reads an option by its short name, for example {@code dispatch-threads}
     * @param property reads a system property
     */
    public static NodeSettings read(UnaryOperator<String> option, UnaryOperator<String> property) {
        var summary = new StringJoiner(", ", "SCIM node settings: ", "");
        int threads = read(option, property, summary, DISPATCH_THREADS, "scim.dispatch.threads", false, 8);
        int capacity = read(option, property, summary, DISPATCH_QUEUE_CAPACITY, "scim.dispatch.queueCapacity", false, 256);
        int blockWarn = read(option, property, summary, DISPATCH_BLOCK_WARN_SECONDS, "scim.dispatch.blockWarnMs", true, 10);
        int http = read(option, property, summary, HTTP_MAX_CONCURRENT, "scim.http.maxConcurrent", false, 32);
        int roleDelay = read(option, property, summary, ROLE_REFRESH_DELAY_SECONDS, "scim.roles.refreshDelaySeconds", false, 60);

        String oldBatch = property.apply(OLD_BULK_BATCH_SIZE);
        long oldBatchSize = 0;
        if (oldBatch != null) {
            oldBatchSize = toInt("-D" + OLD_BULK_BATCH_SIZE, oldBatch, parse("-D" + OLD_BULK_BATCH_SIZE, oldBatch));
            LOGGER.warnf("-D%s is deprecated. Set the component setting users-bulk-batch-size and the option %s%s. "
                + "A component without users-bulk-batch-size still uses the -D value.",
                OLD_BULK_BATCH_SIZE, OPTION_PREFIX, BULK_DRAIN_SIZE);
        }
        String drainValue = option.apply(BULK_DRAIN_SIZE);
        int drain;
        String source;
        if (drainValue != null) {
            String label = "option " + OPTION_PREFIX + BULK_DRAIN_SIZE;
            drain = toInt(label, drainValue, parse(label, drainValue));
            source = "option";
            if (drain > capacity) {
                throw new IllegalArgumentException("Bad SCIM node setting: option " + OPTION_PREFIX + BULK_DRAIN_SIZE
                    + " is " + drain + "; it must not be larger than " + DISPATCH_QUEUE_CAPACITY + " (" + capacity + ")");
            }
        } else {
            // A default must not stop a node that started before, so it stays within the queue.
            drain = (int) Math.min(Math.max(DEFAULT_BULK_DRAIN_SIZE, oldBatchSize), capacity);
            source = oldBatchSize > DEFAULT_BULK_DRAIN_SIZE ? "old -D property" : "default";
        }
        summary.add(BULK_DRAIN_SIZE + "=" + drain + " (" + source + ")");

        // 0 is a valid value here: it turns the drain off.
        String shutdownValue = option.apply(SHUTDOWN_DRAIN_SECONDS);
        int shutdown = DEFAULT_SHUTDOWN_DRAIN_SECONDS;
        if (shutdownValue != null) {
            String label = "option " + OPTION_PREFIX + SHUTDOWN_DRAIN_SECONDS;
            shutdown = "0".equals(shutdownValue.trim()) ? 0 : toInt(label, shutdownValue, parse(label, shutdownValue));
        }
        summary.add(SHUTDOWN_DRAIN_SECONDS + "=" + shutdown + " (" + (shutdownValue == null ? "default" : "option") + ")");
        return new NodeSettings(threads, capacity, blockWarn, http, roleDelay, drain, shutdown, summary.toString());
    }

    /** The old -D batch size, read with the same rules as at startup, or {@code dflt} when it is not set. */
    public static int oldBulkBatchSize(int dflt) {
        String value = System.getProperty(OLD_BULK_BATCH_SIZE);
        String name = "-D" + OLD_BULK_BATCH_SIZE;
        return value == null ? dflt : toInt(name, value, parse(name, value));
    }

    private static int read(UnaryOperator<String> option, UnaryOperator<String> property, StringJoiner summary,
            String name, String oldProperty, boolean oldIsMillis, int dflt) {
        String value = option.apply(name);
        int result;
        String source;
        if (value != null) {
            String label = "option " + OPTION_PREFIX + name;
            result = toInt(label, value, parse(label, value));
            source = "option";
        } else if ((value = property.apply(oldProperty)) != null) {
            long parsed = parse("-D" + oldProperty, value);
            // The old property is in milliseconds. Round up, so a small value does not become zero.
            result = toInt("-D" + oldProperty, value, oldIsMillis ? (parsed + 999) / 1000 : parsed);
            source = "old -D property";
            LOGGER.warnf("-D%s is deprecated. Use the option %s%s.", oldProperty, OPTION_PREFIX, name);
        } else {
            result = dflt;
            source = "default";
        }
        summary.add(name + "=" + result + " (" + source + ")");
        return result;
    }

    private static long parse(String name, String value) {
        long parsed;
        try {
            parsed = Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw bad(name, value);
        }
        if (parsed <= 0) {
            throw bad(name, value);
        }
        return parsed;
    }

    private static int toInt(String name, String value, long parsed) {
        if (parsed > Integer.MAX_VALUE) {
            throw bad(name, value);
        }
        return (int) parsed;
    }

    private static IllegalArgumentException bad(String name, String value) {
        return new IllegalArgumentException("Bad SCIM node setting: " + name + " is '" + value
            + "'; it must be a whole number greater than zero");
    }
}
