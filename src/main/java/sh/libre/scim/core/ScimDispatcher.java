package sh.libre.scim.core;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakTransaction;
import org.keycloak.storage.UserStorageUtil;

import sh.libre.scim.config.NodeSettings;

/**
 * The SCIM work of one session that is not an outbox row: a role refresh
 * request after the commit. Also the worker pool of the reconciler's
 * parallel deletes.
 */
public class ScimDispatcher implements AutoCloseable {

    final private KeycloakSession session;

    /** The pool of {@link #dispatchAsync}. Daemon threads, so they do not block JVM shutdown. */
    private static volatile ExecutorService pool;

    private static ExecutorService pool() {
        var local = pool;
        if (local != null) {
            return local;
        }
        synchronized (ScimDispatcher.class) {
            if (pool == null) {
                var counter = new AtomicInteger();
                pool = Executors.newFixedThreadPool(NodeSettings.require().dispatchThreads(), r -> {
                    var t = new Thread(r, "scim-reconcile-" + counter.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
            }
            return pool;
        }
    }

    /**
     * Runs {@code task} on a pool of {@code dispatch-threads} threads. The
     * reconciler runs its deletes in parallel with it, and waits for all of
     * them. The caller holds the list of deletes in memory already, so the
     * queue of the pool holds no more than that.
     */
    public static CompletableFuture<Void> dispatchAsync(Runnable task) {
        return CompletableFuture.runAsync(task, pool());
    }

    public ScimDispatcher(KeycloakSession session) {
        this.session = session;
    }

    /**
     * Enlists {@code tx} as an after-completion transaction that runs after
     * this session's user-cache invalidation.
     *
     * <p>Keycloak runs after-completion transactions in enlistment order, and
     * the user cache session enlists its invalidation when it is first
     * created. The LDAP sync update path calls the mappers' {@code
     * onImportUserFromLDAP} before it first touches the user cache. Without
     * this, the outbox sender that {@code tx} wakes can read the user from the
     * cache before the invalidation runs, and send an old state. Creating the
     * cache session first puts its invalidation ahead of {@code tx}.
     */
    static void enlistAfterUserCache(KeycloakSession session, KeycloakTransaction tx) {
        UserStorageUtil.userCache(session);
        session.getTransactionManager().enlistAfterCompletion(tx);
    }

    /**
     * Asks for one role refresh of every SCIM component in the realm that has
     * enabled=true and users-enabled=true. The request is made after the
     * caller's transaction commits, so the refresh reads the change it serves.
     * A rollback makes no request.
     */
    public void requestRoleRefresh() {
        var scheduler = RoleRefreshScheduler.current();
        if (scheduler == null) {
            return;
        }
        var realm = session.getContext().getRealm();
        var realmId = realm.getId();
        List<String> componentIds = realm.getComponentsStream()
            .filter(RoleRefreshScheduler::refreshable)
            .map(ComponentModel::getId)
            .toList();
        if (componentIds.isEmpty()) {
            return;
        }
        session.getTransactionManager().enlistAfterCompletion(new KeycloakTransaction() {
            private volatile boolean done = false;

            @Override public void begin() {}

            @Override
            public void commit() {
                componentIds.forEach(id -> scheduler.request(realmId, id));
                done = true;
            }

            @Override
            public void rollback() {
                done = true;
            }

            @Override public void setRollbackOnly() {}
            @Override public boolean getRollbackOnly() { return false; }
            @Override public boolean isActive() { return !done; }
        });
    }

    @Override
    public void close() {
    }
}
