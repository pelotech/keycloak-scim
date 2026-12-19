package sh.libre.scim.event;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ReflectedEventTest {

    /** Stands in for an event type that only a newer Keycloak has. */
    public static class FakeEvent {
        public String getName() {
            return "fake";
        }
    }

    private static final String FAKE = ReflectedEventTest.class.getName() + "$FakeEvent";

    @Test
    void aPresentTypeMatchesAndReadsItsGetters() {
        var type = ReflectedEvent.find(FAKE, "getName");

        assertThat(type).isNotNull();
        assertThat(type.matches(new FakeEvent())).isTrue();
        assertThat(type.matches("other")).isFalse();
        assertThat(type.get(new FakeEvent(), "getName")).isEqualTo("fake");
    }

    @Test
    void aMissingTypeOrGetterTurnsTheHandlerOff() {
        assertThat(ReflectedEvent.find("org.keycloak.NoSuchEvent", "getName")).isNull();
        assertThat(ReflectedEvent.find(FAKE, "getName", "getNoSuchThing")).isNull();
    }
}
