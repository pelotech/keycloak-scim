package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import sh.libre.scim.outbox.OutboxWork.Change;

class OutboxSendsTest {

    @Test
    void aChangeIsSentOnlyWhenTheStateDiffersFromTheServers() {
        var rows = List.of(
            new Change("joined", true),
            new Change("left", false),
            new Change("joinedAndLeft", true), new Change("joinedAndLeft", false),
            // Two nodes: the add has the lower id but committed last, so the user is a member.
            new Change("raced", true), new Change("raced", false));
        var members = Set.of("joined", "raced");

        assertThat(OutboxSends.fromState(rows, members::contains))
            .containsExactly(new Change("joined", true), new Change("left", false), new Change("raced", true));
    }

    @Test
    void aChangeThatKeycloakUndidIsNotSent() {
        assertThat(OutboxSends.fromState(List.of(new Change("u", true)), u -> false)).isEmpty();
    }
}
