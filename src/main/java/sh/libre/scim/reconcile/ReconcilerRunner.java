package sh.libre.scim.reconcile;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;
import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.core.GroupAdapter;
import sh.libre.scim.core.ScimClient;
import sh.libre.scim.core.ScimDispatcher;
import sh.libre.scim.core.UserAdapter;
import sh.libre.scim.jpa.ScimResource;
import sh.libre.scim.ldap.ScimLdapStorageMapper;
import sh.libre.scim.storage.ScimStorageProviderFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * One reconciliation pass for a single SCIM provider component: walks the
 * realm's federation-linked users, evaluates configured witnesses, and issues
 * a SCIM DELETE (or an active:false deactivation, under
 * users-removal=deactivate) via the existing {@link ScimClient} for each user
 * every witness agrees is absent.
 *
 * <p>Scope note: we do not delete the local {@code UserModel}. That is
 * Keycloak's responsibility (see upstream issue #35235); when upstream lands
 * the fix, admin {@code USER/DELETE} events will fire and the existing event
 * listener will propagate. Until then, SCIM stays consistent with LDAP even
 * while Keycloak holds orphan {@code UserModel} rows locally.
 */
public class ReconcilerRunner {

    private static final Logger LOGGER = Logger.getLogger(ReconcilerRunner.class);

    /** Outcome of one reconciliation pass. */
    public record ReconcileResult(int usersDeprovisioned, int groupsDeleted, String userDeleteMode) {

        /** For the status route: "removed 3 users (deactivate) and 1 groups". */
        public String describe() {
            return "removed " + usersDeprovisioned + " users (" + userDeleteMode + ") and " + groupsDeleted
                + " groups";
        }
    }

    /**
     * What one pass would remove, before it sends anything.
     *
     * @param users the Keycloak ids of the users to remove
     * @param usersChecked the user mappings that the pass checked: not local-only, not already deactivated
     * @param groups the Keycloak ids of the groups to remove
     * @param groupsChecked the group mappings that the pass checked
     * @param userRemoval {@code delete} or {@code deactivate}
     * @param userNames the username of each of the first {@link #MAX_NAMED} users, by id; null for a user that is gone
     * @param groupNames the name of each of the first {@link #MAX_NAMED} groups, by id; null for a group that is gone
     */
    public record Plan(List<String> users, int usersChecked, List<String> groups, int groupsChecked,
            String userRemoval, Map<String, String> userNames, Map<String, String> groupNames) {

        public Plan(List<String> users, int usersChecked, List<String> groups, int groupsChecked,
                String userRemoval) {
            this(users, usersChecked, groups, groupsChecked, userRemoval, Map.of(), Map.of());
        }
    }

    /** The most users, and the most groups, that a plan names. It bounds the dry-run answer. */
    public static final int MAX_NAMED = 100;

    /** A pass that removes this many resources of one type, or fewer, is never stopped by the guard. */
    public static final int GUARD_FLOOR = 10;

    /**
     * Why the mass-removal guard stops this plan, or empty when it may run.
     * The guard stops a pass that would remove more than {@code maxPercent}
     * percent of the checked users, or of the checked groups, and more than
     * {@link #GUARD_FLOOR} of them. An LDAP outage or an empty search makes
     * every user look stale, and this stops the pass that would follow.
     */
    public static java.util.Optional<String> guardRefusal(Plan plan, int maxPercent) {
        var reasons = new ArrayList<String>();
        check("users", plan.users().size(), plan.usersChecked(), maxPercent).ifPresent(reasons::add);
        check("groups", plan.groups().size(), plan.groupsChecked(), maxPercent).ifPresent(reasons::add);
        return reasons.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(String.join("; ", reasons)
            + ". " + ScimSettings.LDAP_RECONCILER_MAX_REMOVAL_PERCENT + " is " + maxPercent
            + ". Check the LDAP connection and search first, then run with force=true if the removals are right");
    }

    private static java.util.Optional<String> check(String type, int removals, int checked, int maxPercent) {
        // Integer math: removals / checked > maxPercent / 100.
        if (removals <= GUARD_FLOOR || (long) removals * 100 <= (long) maxPercent * checked) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of("the pass would remove " + removals + " of " + checked + " " + type);
    }

    private final KeycloakSession session;
    private final ComponentModel scimProvider;
    /** Stale-liveness threshold; consumed by the USER phase only (the group phase uses member presence, not timestamps). */
    private final Duration staleThreshold;

    public ReconcilerRunner(KeycloakSession session, ComponentModel scimProvider,
                            Duration staleThreshold) {
        this.session = session;
        this.scimProvider = scimProvider;
        this.staleThreshold = staleThreshold;
    }

    /** Finds what this pass would remove, and sends nothing. */
    public Plan plan() {
        var realm = session.getContext().getRealm();
        var em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
        List<AbsenceWitness> witnesses = List.of(
            new StaleAttributeWitness(
                ScimLdapStorageMapper.LAST_SEEN_ATTRIBUTE,
                staleThreshold,
                Instant.now())
        );

        boolean deactivateMode = "deactivate".equals(
            ScimSettings.of(scimProvider).usersRemoval());

        // Iterate our own mappings rather than Keycloak's user list. Walking
        // Keycloak's users triggers federation enumeration, which can silently
        // drop users whose upstream entry has disappeared (exactly the case
        // we're trying to detect). The mapping table persists independently
        // of federation state, so it's a stable anchor for "who have we ever
        // propagated to this SCIM provider."
        var mappings = em.createNamedQuery("findByComponentAndType", ScimResource.class)
            .setParameter("realmId", realm.getId())
            .setParameter("componentId", scimProvider.getId())
            .setParameter("type", "User")
            .getResultList();

        LOGGER.debugf("Reconciler: %d mapped User resources for SCIM provider %s",
            mappings.size(), scimProvider.getId());

        // Phase 1: identify mappings to delete. Sequential, in this session
        // (witness evaluation is local and cheap; getUserById is a single
        // local lookup). For 10k mappings this is ~10s — dwarfed by Phase 2's
        // HTTP cost in the synchronous version.
        List<String> toDelete = new ArrayList<>();
        var userNames = new java.util.LinkedHashMap<String, String>();
        int usersChecked = 0;
        for (ScimResource m : mappings) {
            if (skipAlreadyDeactivated(deactivateMode, m.getDeactivatedAt())) {
                continue;
            }
            var user = session.users().getUserById(realm, m.getId());
            boolean shouldDelete;
            if (user == null) {
                // Orphaned mapping: the local UserModel is gone (federation
                // enumeration dropped it, or someone deleted it). SCIM
                // sink shouldn't keep the resource either.
                shouldDelete = true;
            } else if (user.getFederationLink() == null) {
                // Local-only user; out of scope for the LDAP reconciler.
                continue;
            } else {
                shouldDelete = ReconciliationDecision.shouldDelete(user, witnesses);
            }
            usersChecked++;
            if (shouldDelete) {
                toDelete.add(m.getId());
                if (userNames.size() < MAX_NAMED) {
                    userNames.put(m.getId(), user == null ? null : user.getUsername());
                }
            }
        }

        var groupNames = new java.util.LinkedHashMap<String, String>();
        var groupScan = scanGroups(groupNames);
        return new Plan(List.copyOf(toDelete), usersChecked, groupScan.getKey(), groupScan.getValue(),
            deactivateMode ? "deactivate" : "delete",
            java.util.Collections.unmodifiableMap(userNames), java.util.Collections.unmodifiableMap(groupNames));
    }

    /**
     * Sends the removals of a plan.
     *
     * @return the outcome of this pass: users deprovisioned (deleted or
     *     deactivated, per the reported mode) and groups deleted.
     */
    public ReconcileResult execute(Plan plan) {
        var realm = session.getContext().getRealm();
        List<String> toDelete = plan.users();
        int usersDeprovisioned;
        if (toDelete.isEmpty()) {
            usersDeprovisioned = 0;
        } else {
            // Phase 2: parallel SCIM DELETEs via the shared worker pool.
            // Each worker opens its own KeycloakSession (so mapping cleanup runs
            // in its own transaction) and constructs a ScimClient bound to that
            // session. The N HTTP calls saturate the worker pool's concurrency
            // budget instead of serializing on the caller's thread.
            //
            // Sized at ScimDispatcher.dispatchAsync's pool (default 8). For 1k
            // deletes at ~43 ms HTTP each: synchronous ~46 s -> parallel ~5.4 s
            // (matches the import-side gain).
            var sessionFactory = session.getKeycloakSessionFactory();
            var realmId = realm.getId();
            var componentId = scimProvider.getId();

            List<CompletableFuture<Void>> futures = new ArrayList<>(toDelete.size());
            var settings = ScimSettings.of(scimProvider);
            if (settings.usersBulkDelete()) {
                // One task, one transaction and one /Bulk request for each batch.
                int size = settings.usersBulkBatchSize();
                for (int from = 0; from < toDelete.size(); from += size) {
                    var batch = List.copyOf(toDelete.subList(from, Math.min(toDelete.size(), from + size)));
                    futures.add(dispatchRemoval(sessionFactory, realmId, componentId,
                        client -> client.removeUsersInBulk(batch, size)));
                }
            } else {
                for (String userId : toDelete) {
                    futures.add(dispatchRemoval(sessionFactory, realmId, componentId,
                        client -> client.delete(UserAdapter::new, userId)));
                }
            }

            try {
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
            } catch (CompletionException e) {
                // Individual delete failures are logged inside ScimClient.delete;
                // join() throws if ANY future completed exceptionally. We don't
                // want one failed delete to abort the count or prevent the
                // others from finishing — they've already run by the time join()
                // sees the exception. Just log and return what we attempted.
                LOGGER.warnf(e.getCause(), "reconciler: one or more parallel deletes failed");
            }
            usersDeprovisioned = toDelete.size();
        }

        int groupsDeleted = removeGroups(plan.groups());
        return new ReconcileResult(usersDeprovisioned, groupsDeleted, plan.userRemoval());
    }

    /** Runs one removal task in the worker pool, in its own session and transaction. */
    private static CompletableFuture<Void> dispatchRemoval(KeycloakSessionFactory sessionFactory,
            String realmId, String componentId, java.util.function.Consumer<ScimClient> removal) {
        return ScimDispatcher.dispatchAsync(() -> {
            KeycloakModelUtils.runJobInTransaction(sessionFactory, workerSession -> {
                var workerRealm = workerSession.realms().getRealm(realmId);
                if (workerRealm == null) return;
                workerSession.getContext().setRealm(workerRealm);
                var component = workerRealm.getComponent(componentId);
                if (component == null
                    || !ScimStorageProviderFactory.ID.equals(component.getProviderId())) {
                    return;
                }
                removal.accept(new ScimClient(component, workerSession));
            });
        });
    }

    /**
     * True when the user phase can skip this mapping without HTTP: deactivate
     * mode and an already-flagged row. In delete mode a flagged mapping (left
     * over from a mode flip) is deleted like any other orphan; if the consumer
     * already removed the resource, the DELETE 404s into a no-op.
     * Package-private for tests.
     */
    static boolean skipAlreadyDeactivated(boolean deactivateMode, Long deactivatedAt) {
        return deactivateMode && deactivatedAt != null;
    }

    enum GroupAction { DELETE, KEEP }

    /**
     * Classifies a group mapping for the member-presence reconciler.
     *
     * <ul>
     *   <li>{@code null} group — local model gone (orphan backstop) → DELETE.</li>
     *   <li>{@code !hasMembers} — the LDAP group was renamed-away or deleted;
     *       Keycloak drains its members to zero during the next full sync
     *       → DELETE.</li>
     *   <li>Has members — group is still active in LDAP → KEEP.</li>
     * </ul>
     *
     * No federation filter is needed: a purely local group will have members
     * (real users) and is therefore kept.
     */
    static GroupAction classifyGroup(GroupModel group, boolean hasMembers) {
        if (group == null) {
            return GroupAction.DELETE;
        }
        return hasMembers ? GroupAction.KEEP : GroupAction.DELETE;
    }

    /**
     * The group reconciliation phase, mirroring the user phase: Phase 1 scans
     * our group mappings sequentially in this session, classifying each into a
     * delete bucket; Phase 2 dispatches those deletes in parallel over the
     * shared worker pool.
     *
     * @return the ids of the groups to delete, and the count of group mappings checked
     */
    private Map.Entry<List<String>, Integer> scanGroups(Map<String, String> names) {
        var realm = session.getContext().getRealm();
        var em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
        var mappings = em.createNamedQuery("findByComponentAndType", ScimResource.class)
            .setParameter("realmId", realm.getId())
            .setParameter("componentId", scimProvider.getId())
            .setParameter("type", "Group")
            .getResultList();

        List<String> toDelete = new ArrayList<>();
        for (ScimResource m : mappings) {
            var group = session.groups().getGroupById(realm, m.getId());
            boolean hasMembers = group != null
                && session.users().getGroupMembersStream(realm, group).findAny().isPresent();
            if (classifyGroup(group, hasMembers) == GroupAction.DELETE) {
                toDelete.add(m.getId());
                if (names.size() < MAX_NAMED) {
                    names.put(m.getId(), group == null ? null : group.getName());
                }
            }
        }
        return Map.entry(List.copyOf(toDelete), mappings.size());
    }

    /** Phase 2 of the group phase: the deletes, in parallel over the worker pool. */
    private int removeGroups(List<String> toDelete) {
        if (toDelete.isEmpty()) {
            return 0;
        }
        var realm = session.getContext().getRealm();

        var sessionFactory = session.getKeycloakSessionFactory();
        var realmId = realm.getId();
        var componentId = scimProvider.getId();
        // Worker scaffolding mirrors the user phase intentionally; with only two call sites a
        // shared abstraction would trade readable locality for indirection.
        List<CompletableFuture<Void>> futures = new ArrayList<>(toDelete.size());
        var settings = ScimSettings.of(scimProvider);
        if (settings.groupsBulkDelete()) {
            // As for users: one task, one transaction and one /Bulk request for each batch.
            int size = settings.usersBulkBatchSize();
            for (int from = 0; from < toDelete.size(); from += size) {
                var batch = List.copyOf(toDelete.subList(from, Math.min(toDelete.size(), from + size)));
                futures.add(dispatchRemoval(sessionFactory, realmId, componentId,
                    client -> client.removeGroupsInBulk(batch, size)));
            }
        } else {
            for (String id : toDelete) {
                futures.add(dispatchGroupOp(sessionFactory, realmId, componentId, id));
            }
        }
        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        } catch (CompletionException e) {
            LOGGER.warnf(e.getCause(), "reconciler: one or more parallel group deletes failed");
        }
        return toDelete.size();
    }

    private CompletableFuture<Void> dispatchGroupOp(
            KeycloakSessionFactory sessionFactory,
            String realmId, String componentId, String groupId) {
        return ScimDispatcher.dispatchAsync(() ->
            KeycloakModelUtils.runJobInTransaction(sessionFactory, workerSession -> {
                var workerRealm = workerSession.realms().getRealm(realmId);
                if (workerRealm == null) return;
                workerSession.getContext().setRealm(workerRealm);
                var component = workerRealm.getComponent(componentId);
                if (component == null
                    || !ScimStorageProviderFactory.ID.equals(component.getProviderId())) {
                    return;
                }
                new ScimClient(component, workerSession).delete(GroupAdapter::new, groupId);
            }));
    }
}
