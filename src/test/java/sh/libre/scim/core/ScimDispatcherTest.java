package sh.libre.scim.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakTransaction;
import org.keycloak.models.KeycloakTransactionManager;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.cache.UserCache;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import sh.libre.scim.storage.ScimStorageProviderFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ScimDispatcherTest {

    @Mock KeycloakSession session;
    @Mock KeycloakContext context;
    @Mock RealmModel realm;
    @Mock ComponentModel unrelatedComponent;

    private ScimDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        when(session.getContext()).thenReturn(context);
        when(context.getRealm()).thenReturn(realm);
        dispatcher = new ScimDispatcher(session);
    }

    @Test
    void runDoesNothingWhenNoProvidersConfigured() {
        when(realm.getComponentsStream()).thenReturn(Stream.empty());

        var invoked = new AtomicBoolean(false);
        dispatcher.run(ScimDispatcher.SCOPE_USER, client -> invoked.set(true));

        assertFalse(invoked.get(), "consumer should not be invoked when no providers are configured");
    }

    @Test
    void runDoesNothingWhenProviderIdDoesNotMatch() {
        when(unrelatedComponent.getProviderId()).thenReturn("some-other-provider");
        when(realm.getComponentsStream()).thenReturn(Stream.of(unrelatedComponent));

        var invoked = new AtomicBoolean(false);
        dispatcher.run(ScimDispatcher.SCOPE_USER, client -> invoked.set(true));

        assertFalse(invoked.get(), "consumer should not be invoked for non-SCIM providers");
    }

    @Mock KeycloakTransactionManager transactionManager;
    @Mock KeycloakTransaction userCacheInvalidation;
    @Mock UserCache userCache;
    @Mock UserModel user;

    /**
     * Keycloak runs after-completion transactions in enlistment order, and the
     * user cache session enlists its invalidation in its constructor. The LDAP
     * sync update path first touches the user cache only after the mappers ran,
     * so the async SCIM dispatch must make the cache session exist first;
     * otherwise its worker can read a stale cached user.
     */
    private List<KeycloakTransaction> recordAfterCompletionOrder() {
        var enlisted = new ArrayList<KeycloakTransaction>();
        when(session.getTransactionManager()).thenReturn(transactionManager);
        doAnswer(inv -> enlisted.add(inv.getArgument(0)))
                .when(transactionManager).enlistAfterCompletion(any());
        // Mirrors UserCacheSession's constructor.
        when(session.getProvider(UserCache.class)).thenAnswer(inv -> {
            transactionManager.enlistAfterCompletion(userCacheInvalidation);
            return userCache;
        });
        var scim = new ComponentModel();
        scim.setId("scim-1");
        scim.setProviderId(ScimStorageProviderFactory.ID);
        scim.getConfig().putSingle("propagation-user", "true");
        when(realm.getComponentsStream()).thenReturn(Stream.of(scim));
        return enlisted;
    }

    @Test
    void runAsyncIsSubmittedAfterTheUserCacheInvalidation() {
        var enlisted = recordAfterCompletionOrder();

        dispatcher.runAsync(ScimDispatcher.SCOPE_USER, (client, workerSession) -> { });

        assertEquals(2, enlisted.size());
        assertSame(userCacheInvalidation, enlisted.get(0),
                "user cache invalidation must run before the SCIM worker is submitted");
    }

    @Test
    void dispatchUserCreateIsSubmittedAfterTheUserCacheInvalidation() {
        var enlisted = recordAfterCompletionOrder();
        when(user.getId()).thenReturn("user-1");

        dispatcher.dispatchUserCreate(user);

        assertEquals(2, enlisted.size());
        assertSame(userCacheInvalidation, enlisted.get(0),
                "user cache invalidation must run before the SCIM worker is submitted");
    }
}
