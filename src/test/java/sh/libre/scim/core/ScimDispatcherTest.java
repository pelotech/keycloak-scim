package sh.libre.scim.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakTransaction;
import org.keycloak.models.KeycloakTransactionManager;
import org.keycloak.models.cache.UserCache;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ScimDispatcherTest {

    @Mock KeycloakSession session;
    @Mock KeycloakTransactionManager transactionManager;
    @Mock KeycloakTransaction userCacheInvalidation;
    @Mock KeycloakTransaction tx;
    @Mock UserCache userCache;

    /**
     * Keycloak runs after-completion transactions in enlistment order, and the
     * user cache session enlists its invalidation in its constructor. The LDAP
     * sync update path first touches the user cache only after the mappers ran,
     * so the wake of the outbox sender must make the cache session exist
     * first; otherwise the sender can read a stale cached user.
     */
    @Test
    void theTransactionRunsAfterTheUserCacheInvalidation() {
        var enlisted = new ArrayList<KeycloakTransaction>();
        when(session.getTransactionManager()).thenReturn(transactionManager);
        doAnswer(inv -> enlisted.add(inv.getArgument(0)))
                .when(transactionManager).enlistAfterCompletion(any());
        // Mirrors UserCacheSession's constructor.
        when(session.getProvider(UserCache.class)).thenAnswer(inv -> {
            transactionManager.enlistAfterCompletion(userCacheInvalidation);
            return userCache;
        });

        ScimDispatcher.enlistAfterUserCache(session, tx);

        assertEquals(2, enlisted.size());
        assertSame(userCacheInvalidation, enlisted.get(0));
        assertSame(tx, enlisted.get(1));
    }
}
