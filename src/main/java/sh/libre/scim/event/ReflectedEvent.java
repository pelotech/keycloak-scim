package sh.libre.scim.event;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import org.jboss.logging.Logger;

/**
 * A Keycloak event type that only newer Keycloak versions have. The plugin
 * compiles against an older Keycloak, so it finds the type and its getters
 * by name, once. On a version without them, {@link #find} returns null and
 * the handler stays off.
 */
final class ReflectedEvent {

    private static final Logger LOGGER = Logger.getLogger(ReflectedEvent.class);

    private final Class<?> type;
    private final Map<String, Method> getters;

    private ReflectedEvent(Class<?> type, Map<String, Method> getters) {
        this.type = type;
        this.getters = getters;
    }

    /** The event type with these getters, or null if this Keycloak version lacks any of them. */
    static ReflectedEvent find(String className, String... getterNames) {
        try {
            var type = Class.forName(className, false, ReflectedEvent.class.getClassLoader());
            var getters = new HashMap<String, Method>();
            for (String name : getterNames) {
                getters.put(name, type.getMethod(name));
            }
            return new ReflectedEvent(type, getters);
        } catch (ClassNotFoundException | NoSuchMethodException | LinkageError e) {
            return null;
        }
    }

    boolean matches(Object event) {
        return type.isInstance(event);
    }

    /** The getter's value, or null if the call fails. */
    Object get(Object event, String getter) {
        try {
            return getters.get(getter).invoke(event);
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.debugf(e, "SCIM: cannot call %s on %s", getter, event.getClass().getName());
            return null;
        }
    }
}
