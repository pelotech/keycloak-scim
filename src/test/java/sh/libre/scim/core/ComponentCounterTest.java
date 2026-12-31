package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class ComponentCounterTest {

    @Test
    void countsEachComponentAndStopsAtZero() {
        var counter = new ComponentCounter();
        counter.increment("a");
        counter.increment("a");
        counter.increment("b");

        counter.decrementAll(List.of("a", "b"), id -> id);
        counter.decrement("b");

        assertThat(counter.get("a")).isEqualTo(1);
        assertThat(counter.get("b")).isZero();
        assertThat(counter.get("never")).isZero();
    }
}
