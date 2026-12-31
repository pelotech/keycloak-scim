package sh.libre.scim.core;

import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * A count for each component. A count that goes to zero is removed, so the
 * map holds only the components that have work now.
 */
final class ComponentCounter {

    private final ConcurrentHashMap<String, Integer> counts = new ConcurrentHashMap<>();

    void increment(String componentId) {
        counts.merge(componentId, 1, Integer::sum);
    }

    void decrement(String componentId) {
        counts.computeIfPresent(componentId, (id, count) -> count <= 1 ? null : count - 1);
    }

    /** Decrements the component of each item once. */
    <T> void decrementAll(Collection<T> items, Function<T, String> componentOf) {
        for (T item : items) {
            decrement(componentOf.apply(item));
        }
    }

    int get(String componentId) {
        return counts.getOrDefault(componentId, 0);
    }
}
