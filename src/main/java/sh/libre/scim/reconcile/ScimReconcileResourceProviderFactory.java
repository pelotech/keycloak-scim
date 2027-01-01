package sh.libre.scim.reconcile;

import java.util.HashSet;
import java.util.Set;


import org.keycloak.Config;
import org.keycloak.connections.httpclient.HttpClientProvider;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.provider.Provider;
import org.keycloak.services.resource.RealmResourceProvider;
import org.keycloak.services.resource.RealmResourceProviderFactory;

public class ScimReconcileResourceProviderFactory implements RealmResourceProviderFactory {

    public static final String ID = "scim-reconcile";

    @Override
    public String getId() {
        return ID;
    }

    @Override
    public RealmResourceProvider create(KeycloakSession session) {
        return new ScimReconcileResourceProvider(session);
    }

    @Override
    public void init(Config.Scope config) {
        // no-op
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        // no-op
    }

    /**
     * The providers that a send in progress needs. Keycloak closes this
     * factory, and with it the outbox sender, before them.
     */
    @Override
    public Set<Class<? extends Provider>> dependsOn() {
        var types = new HashSet<Class<? extends Provider>>(Set.of(JpaConnectionProvider.class, HttpClientProvider.class));
        // Neither is on the compile classpath.
        // Infinispan: its close stops all caches, also the realm cache.
        addIfPresent(types, "org.keycloak.connections.infinispan.InfinispanConnectionProvider");
        // User storage: the LDAP factory's close drops its LDAP connections, and a
        // task that reads an LDAP user then fails.
        addIfPresent(types, "org.keycloak.storage.UserStorageProvider");
        return types;
    }

    private static void addIfPresent(Set<Class<? extends Provider>> types, String className) {
        try {
            types.add(Class.forName(className).asSubclass(Provider.class));
        } catch (ClassNotFoundException e) {
            // Not in this Keycloak, so there is nothing to keep open.
        }
    }

    @Override
    public void close() {
        // Only this factory stops the sender. Its dependsOn() makes Keycloak close it before
        // the caches, the database, the HTTP client and user storage, which a send in progress needs.
        // The outbox rows stay in the database, so a stop only gives back the leases. It needs the database too.
        sh.libre.scim.outbox.OutboxSender.stop();
    }
}
