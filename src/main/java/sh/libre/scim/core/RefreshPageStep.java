package sh.libre.scim.core;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import jakarta.persistence.EntityManager;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.storage.user.SynchronizationResult;
import sh.libre.scim.config.ScimSettings;

/**
 * Pages sync-export through Keycloak's local user table by username, one
 * transaction per page. {@link #forGroups} pages through the local group
 * table by group ID in the same way.
 *
 * <p>The cursor is the last username examined. Each page reads the next rows
 * of {@code (id, username)} straight from {@code UserEntity}. It then loads
 * each user through the SPI. A user removed during the sync therefore cannot
 * shift the position of any other user. A page shorter than requested marks
 * the end, because the query reads raw rows with no validation or federation
 * lookups.
 *
 * <p>A realm and username pair is unique, so the order is total. No row is
 * duplicated or missed at a page boundary. A rename is the exception: a user
 * renamed across the cursor while the sync runs can be seen twice or missed
 * once. Both results are safe, because a push is idempotent and the next run
 * finds the user again.
 *
 * <p>This type and the paging machinery around it stay package-private. A
 * caller in another package starts a sync through the public entry point of
 * this package, so the paging types do not become API.
 *
 * <p>The step checks the lease after every row and stops the page when it is
 * lost. It reports progress for every row it examines, whatever the row's
 * outcome, so a caller watching the lease can tell the run is still alive.
 */
final class RefreshPageStep implements PageStep<String> {

    private static final Logger LOGGER = Logger.getLogger(RefreshPageStep.class);

    /**
     * One row of the page query: a user id and the username the cursor moves
     * by. For a group, both fields hold the group id.
     */
    record UserRow(String id, String username) {}

    /**
     * One page of rows and the request that read them.
     *
     * @param after the cursor this page starts from; null for the first page
     * @param size the largest number of rows the query could return. It is also
     *     the throttle threshold. The two cannot disagree, because the runner
     *     passes one value for both.
     * @param rows what the query returned, in username order
     */
    record Page(String after, int size, List<UserRow> rows) {}

    /**
     * Where the row loop stopped and why. It holds everything a page outcome
     * needs except the counters, which the caller owns.
     */
    record PageProgress(String cursor, boolean progressed, boolean exhausted, StopReason stopReason) {}

    // One prefix, so the two query strings cannot drift apart. They stay split
    // rather than one string with an optional clause, because JPQL cannot bind
    // a parameter to null and still mean "no bound".
    //
    // Enabled users, and disabled users that this component already sent, so
    // that a user disabled without an event gets active=false. A disabled user
    // with no mapping is never created. Service accounts are excluded, unlike
    // the SPI search refresh used to call: they are client credentials rather
    // than people. The exists clause binds the first four columns of the
    // SCIM_RESOURCE primary key.
    private static final String PAGE_FILTER = """
        select u.id, u.username from UserEntity u
         where u.realmId = :realmId
           and u.serviceAccountClientLink is null
           and (u.enabled = true
                or exists (select 1 from ScimResource r
                            where r.id = u.id and r.realmId = :realmId
                              and r.type = 'User' and r.componentId = :componentId))""";

    private static final String PAGE_ORDER = "\n order by u.username";

    private static final String FIRST_PAGE = PAGE_FILTER + PAGE_ORDER;

    private static final String NEXT_PAGE = PAGE_FILTER + "\n   and u.username > :after" + PAGE_ORDER;

    // Realm groups only. Type 0 leaves out the groups of an organization,
    // as Keycloak's own group list does.
    private static final String GROUP_FILTER = "select g.id from GroupEntity g where g.realm = :realmId and g.type = 0";

    private static final String FIRST_GROUP_PAGE = GROUP_FILTER + " order by g.id";

    private static final String NEXT_GROUP_PAGE = GROUP_FILTER + " and g.id > :after order by g.id";

    private final KeycloakSessionFactory sessionFactory;
    private final String realmId;
    private final ComponentModel model;
    /**
     * The wall-clock time a page may spend before it stops between rows. It
     * bounds the number of rows, not the transaction. One push has a normal
     * worst case near 43 seconds, a token refresh doubles that, and each
     * fallback adds more, so a page can run well past this value. The caller
     * must not size the transaction timeout from it.
     */
    private final Duration pageBudget;
    private final Clock clock;
    private final SyncErrorPolicy policy;
    private final BooleanSupplier leaseLost;
    private final Runnable progressReporter;
    /** What the refresh sends. See {@link ScimClient#refreshOne}. */
    private final RefreshMode mode;
    // The runner keeps one step for the whole run, so the count crosses pages.
    private final ThrottleStreak throttleStreak = new ThrottleStreak();
    /** True when the step pages through groups instead of users. */
    private boolean groups;

    /**
     * @param leaseLost whether this run has lost the component's lease. The
     *     step checks it after every row and ends the page when it is true.
     * @param progressReporter reports one examined row. The step calls it for
     *     every row, whatever the row's outcome.
     */
    RefreshPageStep(KeycloakSessionFactory sessionFactory, String realmId, ComponentModel model,
                    Duration pageBudget, Clock clock, BooleanSupplier leaseLost, Runnable progressReporter) {
        this(sessionFactory, realmId, model, pageBudget, clock, leaseLost, progressReporter, RefreshMode.FULL);
    }

    /** @param mode what the refresh sends */
    RefreshPageStep(KeycloakSessionFactory sessionFactory, String realmId, ComponentModel model,
                    Duration pageBudget, Clock clock, BooleanSupplier leaseLost, Runnable progressReporter,
                    RefreshMode mode) {
        // Fail at wiring time. A missing argument must not surface inside the
        // first page transaction, after the run has already started.
        this.sessionFactory = Objects.requireNonNull(sessionFactory, "sessionFactory");
        this.realmId = Objects.requireNonNull(realmId, "realmId");
        this.model = Objects.requireNonNull(model, "model");
        this.pageBudget = Objects.requireNonNull(pageBudget, "pageBudget");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.leaseLost = Objects.requireNonNull(leaseLost, "leaseLost");
        this.progressReporter = Objects.requireNonNull(progressReporter, "progressReporter");
        this.mode = Objects.requireNonNull(mode, "mode");
        this.policy = SyncErrorPolicy.fromConfig(ScimSettings.of(model).syncOnFailure());
    }

    /** A step that sends the realm's groups, with their members. */
    static RefreshPageStep forGroups(KeycloakSessionFactory sessionFactory, String realmId, ComponentModel model,
                                     Duration pageBudget, Clock clock, BooleanSupplier leaseLost,
                                     Runnable progressReporter, RefreshMode mode) {
        var step = new RefreshPageStep(sessionFactory, realmId, model, pageBudget, clock, leaseLost,
            progressReporter, mode);
        step.groups = true;
        return step;
    }

    @Override
    public String initialCursor() {
        return null;
    }

    @Override
    public PageOutcome<String> run(String after, int size) {
        return KeycloakModelUtils.runJobInTransactionWithResult(sessionFactory, session -> {
            Instant start = clock.instant(); // the page budget includes the fetch
            var realm = session.realms().getRealm(realmId);
            if (realm == null) {
                LOGGER.warnf("SCIM sync stopped: realm %s is gone", realmId);
                return realmGone(after);
            }
            session.getContext().setRealm(realm); // adapters resolve the component from it
            // The component comes from the constructor, not from this realm.
            // The short worker jobs in this package re-read it, because each is
            // a separate piece of work. A sync is one long job, so its
            // configuration must stay the same from the first page to the last.
            var client = ScimClient.forSyncPage(model, session);
            if (!groups && ScimSettings.of(model).usersBulkReplace()) {
                client.batchUserReplaces(ScimSettings.of(model).usersBulkBatchSize());
            }
            var em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
            var page = new Page(after, size, groups
                ? queryGroupRows(em, realmId, after, size)
                : queryRows(em, realmId, model.getId(), after, size));
            var counters = new SynchronizationResult();
            var transaction = session.getTransactionManager();
            var rowProgress = processRows(page, throttleStreak,
                row -> groups
                    ? refreshGroup(session, realm, client, row.id(), counters)
                    : refreshUser(session, realm, client, row.id(), counters),
                transaction::getRollbackOnly,
                leaseLost,
                () -> overBudget(start, clock.instant(), pageBudget),
                progressReporter);
            rowProgress = sendRestOfBatch(rowProgress,
                () -> refreshLoaded("(replace batch)", client, counters,
                    c -> c.flushUserReplaces(counters, policy)),
                throttleStreak, size, transaction::getRollbackOnly);
            return new PageOutcome<>(rowProgress.cursor(), rowProgress.progressed(),
                rowProgress.exhausted(), counters, rowProgress.stopReason());
        });
    }

    private RefreshOutcome refreshUser(KeycloakSession session, RealmModel realm, ScimClient client, String id,
                                       SynchronizationResult counters) {
        // A cache miss validates a federated user against its directory and
        // returns null if the entry is gone. A cache hit returns the cached
        // copy without that check; removing such users is the reconciler's job.
        var user = session.users().getUserById(realm, id);
        return refreshLoaded(id, user, counters,
            u -> client.refreshOne(UserAdapter::new, u, counters, policy, mode));
    }

    /**
     * Sends one group with its members. A group whose members Keycloak reads
     * from LDAP is skipped: the database has not all of them, so the send
     * would remove the others on the server. The LDAP mapper of this plugin
     * sends those memberships.
     */
    private RefreshOutcome refreshGroup(KeycloakSession session, RealmModel realm, ScimClient client, String id,
                                        SynchronizationResult counters) {
        var group = session.groups().getGroupById(realm, id);
        if (group != null && GroupAdapter.membersInLdap(realm, group)) {
            LOGGER.debugf("SCIM sync: group %s skipped, its members are in LDAP", id);
            return RefreshOutcome.CONTINUE;
        }
        return refreshLoaded(id, group, counters,
            g -> client.refreshOne(GroupAdapter::forSync, g, counters, policy, mode));
    }

    /**
     * The outcome of a page whose realm disappeared during the run. It is
     * exhausted, so the run ends and keeps what the earlier pages committed.
     * It reports progress, so the runner does not treat it as a stuck page.
     */
    static PageOutcome<String> realmGone(String after) {
        return new PageOutcome<>(after, true, true, new SynchronizationResult(), StopReason.NONE);
    }

    /** Reads up to {@code size} user rows after {@code after}, or from the start when it is null. */
    static List<UserRow> queryRows(EntityManager em, String realmId, String componentId, String after, int size) {
        var query = em.createQuery(after == null ? FIRST_PAGE : NEXT_PAGE, Object[].class)
            .setParameter("realmId", realmId)
            .setParameter("componentId", componentId)
            .setMaxResults(size);
        if (after != null) {
            query.setParameter("after", after);
        }
        return query.getResultList().stream()
            .map(r -> new UserRow((String) r[0], (String) r[1]))
            .toList();
    }

    /** Reads up to {@code size} group ids after {@code after}, or from the start when it is null. */
    static List<UserRow> queryGroupRows(EntityManager em, String realmId, String after, int size) {
        var query = em.createQuery(after == null ? FIRST_GROUP_PAGE : NEXT_GROUP_PAGE, String.class)
            .setParameter("realmId", realmId)
            .setMaxResults(size);
        if (after != null) {
            query.setParameter("after", after);
        }
        return query.getResultList().stream().map(id -> new UserRow(id, id)).toList();
    }

    /**
     * Pushes a loaded user, or does nothing when the load found no user.
     *
     * <p>A push can throw a plain runtime exception. The client catches
     * propagation failures only. An isolated fault, such as a racing read of a
     * shared configuration map, must not leave the page. It would roll the
     * transaction back. The rollback discards the mapping rows of the users
     * already pushed. The endpoint keeps their resources, so the next run
     * creates them again. The failure is counted here instead, and the caller
     * goes on to the next user.
     *
     * <p>This guard is safe only for a fault that leaves the transaction
     * usable. A persistence fault marks the transaction rollback-only, and this
     * method cannot tell the two apart. The caller must therefore test the
     * transaction after each user and end the page when it can no longer
     * commit.
     */
    static <U> RefreshOutcome refreshLoaded(String id, U user, SynchronizationResult counters,
            Function<U, RefreshOutcome> push) {
        if (user == null) {
            return RefreshOutcome.CONTINUE;
        }
        try {
            return push.apply(user);
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "SCIM sync: resource %s failed with an unexpected error", id);
            counters.increaseFailed();
            return RefreshOutcome.CONTINUE;
        }
    }

    /**
     * Handles each row in order and reports where the loop stopped. The cursor
     * moves past every row examined, whether it was pushed, skipped or missing.
     *
     * <p>The checks run in this order: the policy stop, the throttle streak,
     * the failed transaction, the lost lease, then the budget. The first four
     * end the run, so they run after every row. The budget only ends the page,
     * so it runs only while rows remain. A short final page therefore reports
     * no budget stop, and the run does not open another transaction to fetch
     * nothing.
     *
     * @param page the rows to handle and the request that read them
     * @param streak the throttle count, which the caller keeps across pages
     * @param handle pushes one user and reports what to do next
     * @param transactionFailed whether the page transaction can no longer commit
     * @param leaseLost whether this run has lost the component's lease
     * @param overBudget whether the page has spent its wall-clock budget
     * @param progressReporter reports one examined row, called before
     *     {@code handle} so every examined row reports whatever happens next
     */
    static PageProgress processRows(Page page, ThrottleStreak streak,
            Function<UserRow, RefreshOutcome> handle, BooleanSupplier transactionFailed,
            BooleanSupplier leaseLost, BooleanSupplier overBudget, Runnable progressReporter) {
        List<UserRow> rows = page.rows();
        String last = page.after();
        StopReason stopReason = StopReason.NONE;
        for (int i = 0; i < rows.size(); i++) {
            progressReporter.run();
            UserRow row = rows.get(i);
            last = row.username();
            RefreshOutcome outcome = handle.apply(row);
            boolean streakIsFull = streak.record(outcome, page.size());
            if (outcome == RefreshOutcome.STOP) {
                stopReason = StopReason.POLICY;
                break;
            }
            if (streakIsFull) {
                LOGGER.errorf("SCIM sync stopped: the endpoint throttled %d users in a row, at cursor %s",
                    streak.count(), last);
                stopReason = StopReason.THROTTLE_STREAK;
                break;
            }
            if (transactionFailed.getAsBoolean()) {
                LOGGER.errorf("SCIM sync stopped: the page transaction cannot commit, at cursor %s", last);
                stopReason = StopReason.TRANSACTION_FAILED;
                break;
            }
            if (leaseLost.getAsBoolean()) {
                LOGGER.errorf("SCIM sync stopped: this run no longer holds the lease, at cursor %s", last);
                stopReason = StopReason.LEASE_LOST;
                break;
            }
            boolean rowsRemain = i + 1 < rows.size();
            if (rowsRemain && overBudget.getAsBoolean()) {
                stopReason = StopReason.PAGE_BUDGET;
                break;
            }
        }
        boolean progressed = rows.isEmpty() || !Objects.equals(last, page.after());
        boolean exhausted = stopReason == StopReason.NONE && rows.size() < page.size();
        return new PageProgress(last, progressed, exhausted, stopReason);
    }

    /**
     * Sends the users that still wait in the replace batch at the end of a
     * page, and turns the result into a stop reason. A stop that ends the run
     * (lost lease, failed transaction, policy, throttle streak) sends nothing:
     * the run is already incomplete. The budget only ends the page, so the
     * rest still goes out before the page commits.
     *
     * @param flush sends the rest of the batch; returns DEFERRED when it is empty
     */
    static PageProgress sendRestOfBatch(PageProgress progress, Supplier<RefreshOutcome> flush,
            ThrottleStreak streak, int pageSize, BooleanSupplier transactionFailed) {
        if (progress.stopReason() != StopReason.NONE && progress.stopReason() != StopReason.PAGE_BUDGET) {
            return progress;
        }
        RefreshOutcome outcome = flush.get();
        StopReason reason;
        if (outcome == RefreshOutcome.STOP) {
            reason = StopReason.POLICY;
        } else if (streak.record(outcome, pageSize)) {
            reason = StopReason.THROTTLE_STREAK;
        } else if (transactionFailed.getAsBoolean()) {
            reason = StopReason.TRANSACTION_FAILED;
        } else {
            return progress;
        }
        LOGGER.errorf("SCIM sync stopped after the last replace batch of the page (%s), at cursor %s",
            reason, progress.cursor());
        return new PageProgress(progress.cursor(), progress.progressed(), false, reason);
    }

    /**
     * Whether the page has spent its budget. The clock is wall-clock, so a step
     * of the system clock can cut a page short or extend it. A monotonic source
     * would be stricter. The loop still ends after one page of rows, so a clock
     * step cannot make a page unbounded.
     */
    static boolean overBudget(Instant start, Instant now, Duration budget) {
        return Duration.between(start, now).compareTo(budget) > 0;
    }

    /**
     * Counts throttled users in a row. A throttling endpoint lets the run walk
     * the whole population and push almost nothing, so a full page of throttles
     * ends the run. The count crosses pages, because the runner keeps one step.
     */
    static final class ThrottleStreak {

        private int count;

        /**
         * Records one user outcome.
         *
         * @param outcome what the push reported for this user
         * @param pageSize how many users a full page holds
         * @return true when the endpoint has throttled a full page in a row
         */
        boolean record(RefreshOutcome outcome, int pageSize) {
            // Any push, any skip and any other failure break the streak.
            // A deferred user sent nothing yet, so it leaves the count alone.
            if (outcome != RefreshOutcome.DEFERRED) {
                count = outcome == RefreshOutcome.THROTTLED ? count + 1 : 0;
            }
            return count >= pageSize;
        }

        int count() {
            return count;
        }
    }
}
