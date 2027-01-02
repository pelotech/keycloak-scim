package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;

import de.captaingoldfish.scim.sdk.common.resources.User;
import org.junit.jupiter.api.Test;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;

import sh.libre.scim.core.exceptions.InvalidResponseFromScimEndpointException;
import sh.libre.scim.wire.WireResult;

class ScimClientCreateResponseTest {

    private ScimClient newClient() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "none");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        model.setConfig(config);
        model.setId("comp-create");
        return new ScimClient(model, mock(KeycloakSession.class));
    }

    /**
     * Regression: a rejected POST has no parsed resource. The old code fell through to
     * {@code adapter.apply(null)} and persisted a phantom mapping. Now the classified
     * taxonomy exception is thrown, so apply/saveMapping are never reached.
     */
    @Test
    @SuppressWarnings("unchecked")
    void unsuccessfulResponse_doesNotApplyOrSaveMapping() {
        var client = newClient();

        Adapter<?, User> adapter = mock(Adapter.class);
        when(adapter.getId()).thenReturn("user-1");

        WireResult<User> response = new WireResult.Rejected<>(400, null, "");

        assertThatThrownBy(() -> client.handleCreateResponse(adapter, response))
            .isInstanceOf(InvalidResponseFromScimEndpointException.class);

        verify(adapter, never()).apply(any(User.class));
        verify(adapter, never()).saveMapping();
    }

    /** The outbox sender reads the Retry-After from the exception, to pause the component. */
    @Test
    @SuppressWarnings("unchecked")
    void throttledResponse_keepsRetryAfterInTheException() {
        var client = newClient();
        Adapter<?, User> adapter = mock(Adapter.class);
        when(adapter.getId()).thenReturn("user-1");

        WireResult<User> response = new WireResult.Rejected<>(429, null, "", Duration.ofSeconds(30));

        assertThatThrownBy(() -> client.handleCreateResponse(adapter, response))
            .isInstanceOfSatisfying(InvalidResponseFromScimEndpointException.class,
                e -> assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(30)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void successfulPartialResponse_capturesIdAndSavesMapping() {
        var client = newClient();

        Adapter<?, User> adapter = mock(Adapter.class);
        var created = new User();
        created.setId("remote-1");

        WireResult<User> response = new WireResult.Ok<>(201, created);

        boolean applied = client.handleCreateResponse(adapter, response);

        assertThat(applied).isTrue();
        verify(adapter).setExternalId("remote-1");
        verify(adapter, never()).apply(any(User.class));
        verify(adapter).saveMapping();
    }
    @Test
    @SuppressWarnings("unchecked")
    void successfulResponseWithoutResource_doesNotSaveMapping() {
        var client = newClient();
        Adapter<?, User> adapter = mock(Adapter.class);
        WireResult<User> response = new WireResult.Ok<>(201, null);
        assertThatThrownBy(() -> client.handleCreateResponse(adapter, response))
            .isInstanceOf(InvalidResponseFromScimEndpointException.class);
        verify(adapter, never()).saveMapping();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullAndEmptySource
    @org.junit.jupiter.params.provider.ValueSource(strings = {" ", "  "})
    @SuppressWarnings("unchecked")
    void successfulResponseWithoutValidId_doesNotSaveMapping(String id) {
        var client = newClient();
        Adapter<?, User> adapter = mock(Adapter.class);
        var created = new User();
        if (id != null) created.setId(id);
        WireResult<User> response = new WireResult.Ok<>(201, created);
        assertThatThrownBy(() -> client.handleCreateResponse(adapter, response))
            .isInstanceOf(InvalidResponseFromScimEndpointException.class);
        verify(adapter, never()).saveMapping();
    }
}
