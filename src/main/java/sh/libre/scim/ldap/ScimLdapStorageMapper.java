package sh.libre.scim.ldap;

import org.jboss.logging.Logger;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;
import org.keycloak.storage.ldap.LDAPStorageProvider;
import org.keycloak.storage.ldap.idm.model.LDAPObject;
import org.keycloak.storage.ldap.idm.query.internal.LDAPQuery;
import org.keycloak.storage.ldap.mappers.LDAPStorageMapper;
import org.keycloak.storage.user.SynchronizationResult;

import javax.naming.AuthenticationException;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import sh.libre.scim.core.PendingChanges;
import sh.libre.scim.jpa.ScimOutboxRow;

public class ScimLdapStorageMapper implements LDAPStorageMapper {

    public static final String LAST_SEEN_ATTRIBUTE = "ldap-federation-last-seen";

    private static final Logger LOGGER = Logger.getLogger(ScimLdapStorageMapper.class);

    private final KeycloakSession session;

    public ScimLdapStorageMapper(KeycloakSession session) {
        this.session = session;
    }

    /**
     * Records the user, and the user's groups, in the outbox. The rows go in
     * the import transaction, and the outbox sender sends them after the
     * commit, from the state it reads then.
     */
    @Override
    public void onImportUserFromLDAP(LDAPObject ldapUser, UserModel user, RealmModel realm, boolean isCreate) {
        LOGGER.debugf("onImportUserFromLDAP user=%s isCreate=%s", user.getUsername(), isCreate);
        user.setSingleAttribute(LAST_SEEN_ATTRIBUTE, Instant.now().toString());

        String userId = user.getId();
        // The group changes of the import are sent from the LdapGroups row, so
        // its membership events must not also be sent.
        PendingChanges.handledByLdap(session, realm, userId);
        PendingChanges.user(session, realm, userId, isCreate ? ScimOutboxRow.CREATE : ScimOutboxRow.REPLACE_ONLY);
        PendingChanges.ldapGroups(session, realm, userId);
    }

    @Override
    public void onRegisterUserToLDAP(LDAPObject ldapUser, UserModel localUser, RealmModel realm) {
        // no-op: Keycloak->LDAP direction is not our concern
    }

    @Override
    public UserModel proxy(LDAPObject ldapUser, UserModel delegate, RealmModel realm) {
        return delegate;
    }

    @Override
    public void beforeLDAPQuery(LDAPQuery query) {
        // no-op
    }

    @Override
    public LDAPStorageProvider getLdapProvider() {
        return null;
    }

    @Override
    public boolean onAuthenticationFailure(LDAPObject ldapUser, UserModel user, AuthenticationException ldapException, RealmModel realm) {
        return false;
    }

    @Override
    public List<UserModel> getGroupMembers(RealmModel realm, GroupModel group, int firstResult, int maxResults) {
        // Must return an empty list, not null. Keycloak's
        // LDAPStorageProvider.getGroupMembersStream iterates over every
        // attached mapper's getGroupMembers and combines the results;
        // a null return value NPEs the stream pipeline.
        return List.of();
    }

    @Override
    public List<UserModel> getRoleMembers(RealmModel realm, RoleModel role, int firstResult, int maxResults) {
        // Same constraint as getGroupMembers — return empty, not null.
        return List.of();
    }

    @Override
    public SynchronizationResult syncDataFromFederationProviderToKeycloak(RealmModel realm) {
        return new SynchronizationResult();
    }

    @Override
    public SynchronizationResult syncDataFromKeycloakToFederationProvider(RealmModel realm) {
        return new SynchronizationResult();
    }

    @Override
    public Set<String> getUserAttributes() {
        return Set.of();
    }

    @Override
    public Set<String> mandatoryAttributeNames() {
        return Set.of();
    }

    @Override
    public void close() {
    }
}
