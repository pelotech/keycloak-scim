# Roadmap

This is the post-1.0 backlog for the fork. 1.0.0 shipped on
2026-05-26. release-please drives versioning from conventional commits,
so this document is forward-looking only. For
what has landed, see [`CHANGELOG.md`](../CHANGELOG.md). For the
release flow, see [`docs/releasing.md`](releasing.md).

Items are grouped by area. None of them block normal operation of the
current release. They are known gaps or refinements.

## 3.0: hardening and consolidation

The 2.x releases added many features, most of them behind opt-in
settings. 3.0 makes the plugin smaller and more solid. It removes old
code, merges settings, and changes the architecture where a major
version is necessary. A new feature goes into 3.0 only if it replaces
old code, or if it is marked "to be decided" below.

3.0 is a major version, so it can break compatibility. Each breaking
change gets `!` in its PR title and a migration note in the upgrade
guide.

1. **The transactional outbox.** This is the core of 3.0. See
   [A transactional outbox](#resilience). It replaces the in-memory
   queues, the shutdown drain, the back-pressure code, and the pending
   work counters. See the
   [design](design/2026-12-31-transactional-outbox-design.md).
   It removes the `admin-on-failure` setting, because a send after the
   commit cannot undo the commit. These items then
   become small changes on top of it:
   - [The repair runs inside the admin request](#scim-protocol-features).
     _Done_ in 3.0.
   - [Coalescing across the cluster](#performance--observability). _Done._
   - [A long `Retry-After` during a sync, and `Retry-After` holds a lane
     thread](#resilience). _Done_ for the outbox. The sync part is not in
     3.0: a pause of the whole sync is new behavior, and a sync that
     fails a page already stops safely and runs again.
   - [Two admin changes to one user can arrive out of
     order](#resilience). _Done._
2. **Remove the compatibility code.** Each item is a breaking change.
   - The setting keys from before 2.0 (`Renames`, `KeyMove`). _Done_ in
     3.0. See [Upgrading to 3.0](upgrading-to-3.0.md#the-setting-keys-from-before-20-are-removed).
     A component that still has an old key must be saved on 2.x first.
     At startup, 3.0 logs a WARN for each such component.
   - The `-D` system properties that node options replaced, for example
     `-Dscim.dispatch.threads` and `-Dscim.dispatch.bulkBatchSize`.
     _Done_ in 3.0. A node that sets one logs a WARN.
   - The full ID lists `usersToRemove` and `groupsToRemove` in the
     reconcile dry run. _Done_ in 3.0. See [Bound the dry run
     response](#reconciler-refinements).
   - **The old keys stay stored.** _Open._ 2.x kept each old key next
     to its new key, and 3.0 does not remove them. They are not read
     and not shown in the form. One of them, `auth-pass`, holds a copy of
     the secret. A later change can remove the old keys on save.
3. **Audit the settings.** A component has 48 settings.
   - Merge the settings that do one job. _Done_ in 3.0:
     `replace-if-match` and `patch-if-match` are now `if-match`. The
     startup move stores the new key.
   - Remove the settings that no deployment needs. _Done_ in 3.0: the
     audit found none. Each setting has a reader and a use.
   - Turn on the opt-ins that proved safe in 2.x. _Done_ in 3.0:
     `if-match`, `users-patch-changed-only`, `users-bulk-replace`,
     `users-bulk-delete`, and `groups-bulk-delete`. A stored `false`
     keeps the 2.x behavior.
4. **Split `ScimClient` again.** _Done_ in 3.0. See [Code
   quality](#code-quality).
5. **Close the open hardening items.** _Done_ in 3.0. The new limits
   that these items found are in their sections, as _Open._
   - [The status shows one node's
     `/ServiceProviderConfig`](#performance--observability).
   - [`If-Match` on member PATCHes](#scim-protocol-features).
   - [The drift check of a server that does not sort uses memory in
     proportion to its size](#scim-protocol-features).
6. [Test the connection from the admin
   console](#performance--observability). _Done_ in 3.0 as a "test on
   save" check box. See
   [the design](design/2027-01-01-test-connection-button-design.md).

Not in 3.0: [A choice to keep the server's
change](#scim-protocol-features). It adds a mode and a new state,
which is the opposite of consolidation.

## Keycloak-internal changes

1.10 sends changes that happen inside Keycloak without an admin event:
identity provider logins and first logins, internal membership, role,
and delete events, workflow steps, and a changed users sync that skips
unchanged users. See [Upgrading from 1.9](upgrading-from-1.9.md).

- **Group stage in the changed users sync.** Done in 2.0. Both syncs send
  each group with its full member list, in pages. The changed users sync
  sends only the groups whose body hash changed.
- **Coalesce group membership changes.** Done in 2.0, off by default.
  With `groups-coalesce-seconds` above 0, a group lane collects the
  changes to one group and sends the state at send time in one request.
  Each node collects only its own changes, with no coordination. The
  changed users sync repairs a rare wrong order between two nodes. See
  [Collected membership changes](configuration.md#collected-membership-changes).
- **End-to-end tests for more paths.** Done. Tests cover workflow
  `set-user-attribute`, `grant-role`, and `disable-user` steps, admin
  deletes, the removal of an invalid LDAP user, the removal of a managed
  organization member, and a role that an identity provider mapper
  grants at login. A custom workflow step takes the same path as
  `disable-user`, because neither fires an event of its own.

## Group propagation overhaul

The 1.0.0 plumbing for group membership changes is correct, but
inefficient at scale. Also, groups federated from LDAP do not
propagate at all. These are the same problem space. A coherent
solution touches both.

- **Incremental PATCH delta.** _Done._ `GROUP_MEMBERSHIP` events now
  dispatch `ScimClient.patchGroupMembership`. When
  `groups-update-method=patch`, this sends a single-member ADD or REMOVE
  PATCH, instead of re-sending the full member list. So a user
  joining a 10k-member group produces a one-member request. REMOVE
  uses the RFC 7644 filter path `members[value eq "..."]`.
  `groups-update-method=put` deployments fall back to the existing full
  `replace`. Verified by `GroupMembershipPatchTest` (wire shape) and
  `ScimGroupPropagationIT` (end-to-end add and remove). A group
  **update** (a rename) on `groups-update-method=patch` now
  also PATCHes only the group's own attributes (`displayName`,
  `externalId`). Membership is maintained by the delta PATCHes.
  Verified by
  `GroupMembershipPatchTest.groupUpdatePatchCarriesOnlyAttributesNotMembers`.
  In 2.0 an export sync also replaces `members`, to repair lost deltas.
  One query reads the member IDs, so there is no per-member lookup.
  (The `groups-update-method=put` full PUT still must send the whole
  resource. It cannot be a partial update.)
- **LDAP-federated group membership.** _Done._ Federated users'
  current group memberships now propagate to SCIM, through
  `ScimLdapStorageMapper.onImportUserFromLDAP` calling
  `ScimClient.ensureGroupMembership`. For each group the imported
  user belongs to, the mapper first ensures the SCIM group exists (an
  idempotent create, skipped when `groups-update-method=put` because the
  `replace` fallback already covers it), then adds the member with a
  single-member delta PATCH. Additions are delta-driven; see
  "membership removal" below, only newly added groups get a PATCH.
  This requires the SCIM provider component to enable both
  `users-enabled=true` and `groups-enabled=true`. Membership
  resolution looks up the user's SCIM mapping under the same
  component ID, so a group-only component cannot resolve members.
  Verified by `EnsureGroupMembershipTest` (unit) and
  `ScimLdapGroupMembershipIT` (integration).
- **LDAP-federated membership removal.** _Done._ A user dropped from
  an LDAP group fires no `GROUP_MEMBERSHIP` event, so removal rides
  the same import hook. On each import, the `SCOPE_GROUP` worker
  compares the user's current groups against a per-component record
  of what it last propagated. It sends a single-member REMOVE PATCH
  for each group the user has left, and a single-member ADD for each
  newly joined group. **Both directions are delta-driven and
  success-tracked**, so a steady-state re-import, where a full sync
  re-fires the hook for every unchanged user, sends zero SCIM
  PATCHes. This removes the prior per-sync re-assertion (measured at
  +1 ADD per member per sync). A failed or skipped ADD or REMOVE is
  left unrecorded or kept, and retried on the next import, the
  lazy-import-lag self-heal. The bookkeeping is stored through
  `UserFederatedStorageProvider` (key
  `scim-propagated-groups-<componentId>`), **not** as a user
  attribute. The diff runs in the post-commit async worker, on a
  re-fetched federated user, whose attributes are read-only under
  `editMode=READ_ONLY` (the common config). Federated storage is the
  JPA-backed local store Keycloak keeps for federated users, and is
  writable there. The member-presence reconciler reaps the now-empty
  group. Verified by `ScimLdapStorageMapperTest` (diff, failed-removal
  retry, and idempotence units) and `ScimLdapGroupMembershipIT`
  (end-to-end remove and loop-safety, run under `READ_ONLY`
  federation).
- **Group rename and delete for federated groups.** _Done
  (delete-based)._ Federated group deletes and renames now propagate
  through a member-presence pass in the reconciler. A mapped group
  with zero members, or a local model that is gone, gets a SCIM
  DELETE. Rename propagates as delete-old-and-create-new: the renamed
  group provisions fresh with a new SCIM ID, and the old, now-
  memberless group is deleted on the next reconcile. Accepted
  limitations: rename produces a new SCIM ID, and SCIM briefly holds
  both the old and new group, for the window between the rename sync
  and the next reconcile pass. Group reconciliation uses the existing
  `ldap-reconciler-enabled` flag. No group-specific threshold is needed;
  the `ldap-reconciler-stale-threshold-seconds` setting and its
  `> fullSyncPeriod` check apply only to the user phase. A
  provisioned group that legitimately loses all its LDAP members is
  also deleted, and re-provisioned when it gains a member again.
  Verified by `ScimGroupReconcileIT` (delete, rename-as-recreate,
  live-group-not-deleted).

## Auth-mode follow-ups

The OAuth 2.0 `CLIENT_CREDENTIALS` mode, shipped in 1.0.0,
deliberately deferred the following. Each item was considered, and
deferred until a concrete identity provider needs it.

- **`private_key_jwt` or mTLS bearer** (RFC 8705).
- **`audience` request parameter.** Keycloak does not honor it on the
  client_credentials request body anyway. Configure audience through
  a token mapper on the client instead.
- **Proactive refresh ahead of expiry.** Lazy refresh, with a
  30-second skew, is in place today. Proactive refresh would use a
  thread for about 1 to 2% throughput at the expiry boundary.

## Reconciler refinements

- **Bloom-filter witness.** Designed in
  [`docs/ldap-federation-support.md`](ldap-federation-support.md), but
  not implemented. This is an extra safeguard against silent
  timestamp-write failures.
- **Phase 1 parallelization.** At 10k mappings, the sequential mapping
  walk plus `getUserById` takes about 10 seconds. This matters only
  at extreme reconciliation volumes. A typical case, deleting a few
  hundred stale users, does not come close to that.
- **Bulk deletes.** _Done in 2.1._ With `users-bulk-delete` (opt-in),
  the reconciler sends its user removals in `/Bulk` requests, with the
  same capability check and fall-back as the replaces. See
  [Bulk removals](configuration.md#bulk-removals).
- **Bulk deactivate with `users-update-method=put`.** _Done_ in 2.4 for
  a server that says `patch.supported: true`: the deactivate is a
  `PATCH` of `active` only, so it goes in `/Bulk` and sends no other
  attribute. A server that does not say so still gets a `GET` and a
  `PUT` for each user.
- **Bulk group removals.** _Done_ in 2.4. `groups-bulk-delete` (off by
  default) sends the reconciler's group `DELETE`s in `/Bulk` requests.
- **A DELETE that got 404 kept the mapping.** _Fixed in 2.1._
  Each reconcile sent the `DELETE` again. Now a `404` removes the
  mapping, as a deactivate already did.
- **A guard against mass removal.** _Done_ in 2.1, on by default
  (`ldap-reconciler-max-removal-percent`, default 10). If a pass would
  remove more than 10 users, or more than 10 groups, and more than the
  percent of the checked ones, it removes nothing. The timed pass logs
  an ERROR. The endpoint returns `409`. `force=true` skips the guard.
  The floor of 10 lets a small realm lose a few users.
- **A dry run for reconcile.** _Done_ in 2.1. `dryRun=true` returns the
  users and groups that the pass would remove, and sends nothing.
- **Show names in the dry run.** _Done_ in 2.4. `users` and `groups`
  list the first 100, with the username or group name.
- **Bound the dry run response.** _Done_ in 3.0. The answer has
  `usersToRemoveCount`, `groupsToRemoveCount`, and the first 100 named
  items (2.4). 3.0 removed the full ID lists `usersToRemove` and
  `groupsToRemove`.
- **The guard ignores users already deactivated.** _Kept, by design._
  In `deactivate` mode, the pass skips users that it deactivated
  before, so they do not count as checked. After many passes, the guard
  gets stricter, and can refuse a pass that is right (then use
  `force=true`). Counting them would make the guard looser: with 90 of
  100 users deactivated, an LDAP outage that makes the last 10 look
  gone is 100% of the active users, but only 10% of all of them. The
  guard is there to stop that pass.

## Resilience

- **Drain the SCIM queue on shutdown.** _Done_ in 2.0, and removed in
  3.0: the outbox keeps the changes in the database, so a stopping node
  has no queue. 2.0 had it on by default
  (`shutdown-drain-seconds`, default 10). Each plugin factory's
  `close()` starts it; the first one does the work. The reconcile
  factory declares the JPA, Infinispan, and HTTP client providers in
  `ProviderFactory.dependsOn()`, so Keycloak closes the plugin before
  them. On 26.5.7 and 26.8.3, every queued task was sent in each start.
  The changed users sync repairs what a stop still loses, memberships
  included. See the
  [release 2.0 design](design/2026-12-24-release-2.0-design.md),
  part 5.
- **SCIM-endpoint 5xx/429 retry.** _Done._ The SCIM SDK returns a 5xx
  response as a `ServerResponse` with `isSuccess()=false`, instead of
  throwing. So resilience4j's exception-based retry did not fire. Now
  `ScimClient`'s `RetryConfig` adds a `retryOnResult(...)` predicate
  (`isRetryableStatus`: 429 and any 5xx), covering create, replace,
  and delete. Verified by
  `ScimResilienceIT#serverErrorIsRetriedAndEventuallySucceeds` and
  `ScimClientRetryTest`.
- **Use `Retry-After` on `429` and `503`.** _Done_ in 2.1. A retried
  answer with `Retry-After` (seconds or an HTTP date) waits that long,
  if it is longer than the backoff. The cap is 30 s for background
  calls and 5 s for a sync or an admin or account event. Each wait uses
  one attempt.
- **A long `Retry-After` during a sync.** _Open._ The outbox part is
  done in 3.0: see the next item. The sync part is still open. A server that asks
  for more than 5 s during a sync gets its retries early, and a sync
  page can fail. Under `sync-on-failure=auto`, a streak of 429 answers
  stops the run. A later change could pause the whole sync for the
  asked time, instead of one call.
- **`Retry-After` holds a lane thread.** _Done_ in 3.0: the lanes are
  gone. An outbox send waits at most 5 s for one `Retry-After`, and the
  outbox backoff does the longer waits. When a send fails after a `429`
  or `503` with a `Retry-After`, all ready rows of the component wait
  that long, at most 5 minutes (`OutboxSender.pauseUntil`). A `/Bulk`
  create that gets a `429` does not pause the component yet: it reports
  failed users, not the answer. _Open._ The first text: a background call
  sleeps on its thread for up to 30 s per attempt. Against a server
  that throttles each call, the lane can stall for minutes. A later
  change could pause the lane once for all its calls.
- **A transactional outbox.** _Partly done_ in 3.0: the table, the
  sender with one lease for each component, the internal events,
  brokered logins, workflow steps, collected membership changes, the
  admin and account events, the LDAP mapper, and bulk creates. 3.0
  removed `admin-on-failure`, the in-memory queues, the shutdown drain,
  and their node options.
  The status, the routes for failed rows, and the outbox metrics are
  done too. So is the perf test (see
  [performance](performance.md#the-outbox-under-a-large-ldap-sync-30)).
  The first plan text follows. Write each
  change to an outbox table, in the transaction of the Keycloak change,
  and let workers send from the table instead of an in-memory queue. A
  change then survives a crash, the shutdown drain is no longer needed,
  failed sends stay visible for an admin to retry, and coalescing
  across the cluster becomes a query. This changes the architecture, so
  it is for a major version.
- **The outbox sends one component after the other.** _Open._ A pass
  sends the due rows of each component whose lease the node holds, one
  component at a time. A slow server delays the other components of the
  node. Send the components in parallel if that matters.
- **The sender can read a user before the cache invalidation.** _Open._
  The rows commit with the Keycloak transaction, and the user cache
  invalidation runs just after the commit. A pass that starts in that
  short time, on the node that holds the lease, or on any node in a
  cluster before the invalidation reaches it, can read the old user
  from the cache and send it. The row is then gone. The next change or
  sync of the user repairs it. A fix could read rows only some time
  after they were written, or read the user around the cache.
- **A full LDAP sync writes two rows for each user.** _Open._ Each
  import writes a user row and an LdapGroups row for each component,
  also for a user that did not change. The send of an unchanged user's
  groups costs one read and no request. The perf test ran with groups
  off, so it wrote one row for each user and did not measure this.
- **A server outage of about 9 minutes turns outbox rows failed.**
  _Done_ in 3.0. A transient failure (a `429`, a `5xx` other than
  `501`, or no connection) now allows 288 more sends, about one more
  day at the 5 minute backoff. Found by the outbox perf test.
- **The sender tries each row during an outage.** _Open, low._ Without
  a `Retry-After`, each row waits only its own backoff, so each row
  costs one failed request per wait. A pause of the whole component
  could stop this, but one bad resource that gets a `500` would then
  slow all others.
- **The outbox indexes keep their peak size.** _Open, low._ After a
  backlog drains, `VACUUM` gives back the table space but not the index
  space (3.4 MiB after 10,000 rows). Postgres reuses the pages. Only a
  very large backlog makes this matter; `REINDEX TABLE CONCURRENTLY`
  then gives the space back. The upgrade guide tells how.
- **Waiting membership rows hold back a pass.** _Done_ in 3.0. A pass
  read the 100 oldest ready rows of a component. When they were all
  membership rows that waited for `groups-coalesce-seconds`, newer
  rows waited behind them. The read now leaves out the membership rows
  that still wait.
- **A failed lease release logs only at debug.** _Done_ in 3.0: it
  logs a WARN. The leases then go stale after 60 s.
- **A held lease after a crash.** _Open, by design._ A node that stops
  without giving back its leases holds them for 60 s, so the rows of its
  components wait that long.
- **Failed outbox rows.** _Open, planned for 3.0._ After 10 failed sends
  the rows stay `failed` and no pass sends them. The status and a retry
  route come with the outbox status work.
- **Membership rows of two nodes can commit out of id order.** _Done_ in
  3.0. A join on one node and a leave on another can commit in an order
  other than their row ids. The outbox now sends each membership change
  from Keycloak's state at send time: the first row of a user tells the
  server's state, and the plugin sends a change only when Keycloak
  differs. Found by `ScimGroupCoalesceClusterIT`.
- **Two admin changes to one user can arrive out of order.** _Done_ in
  3.0. An admin change goes into the outbox, which sends after the
  commit, from the state at send time. A change during a slow send is
  sent after it (`ScimConcurrentAdminIT`).
- **A sync can send an older value after the outbox.** _Open._ A sync
  page reads a user, and sends it outside the outbox. An admin change
  that commits between the read and the send is sent by the outbox, and
  the page can then send the older value. The event clears the body
  hash, so the next changed-users sync sends the Keycloak value again.
  A sync that writes outbox rows would close this.
- **Token-endpoint 5xx/429 retry.** _Done._ `HttpTokenMinter` mints
  tokens outside the SCIM retry path, and used to throw a bare
  `RuntimeException` on any failure. Now
  `OAuthClientCredentialsTokenSource` wraps the mint in a resilience4j
  `Retry` (`maxAttempts(3)`, exponential backoff). It retries
  transient failures: transport faults, 429, and any 5xx, through
  `isRetryableMintFailure`, which reuses
  `ScimClient.isRetryableStatus`. It never retries 4xx config errors.
  The smaller retry budget reflects that mints run under the
  per-component lock. Verified by
  `ScimOidcAuthIT#tokenEndpointTransientErrorIsRetried` and
  `OAuthClientCredentialsTokenSourceRetryTest`.

## SCIM protocol features

- **Follow `/ServiceProviderConfig`.** _Done in 2.1._ The document
  wins over the component settings: `patch.supported`,
  `bulk.maxPayloadSize`, `filter.supported`, and `filter.maxResults`
  and `sort.supported` now count, as `bulk.supported` and
  `bulk.maxOperations` did. The node
  option `service-provider-config-ignore` ignores a field for a server
  whose document is wrong. `etag.supported` is read for the `If-Match`
  item below. See
  [The server's /ServiceProviderConfig](configuration.md#the-servers-serviceproviderconfig).
- **Sort the import pages.** _Done in 2.1._ With `sort.supported`, the
  import asks for its pages sorted by `id`. Offset paging can still
  shift when users are added during the import. Drift detection can use
  the same sort.
- **Show what the server said.** _Done_ in 2.1 for the status
  endpoint, which shows the `/ServiceProviderConfig` fields that the
  node read. _Done_ in 2.2 for the test connection, which shows the
  fields that it read.
- **`changePassword` in `/ServiceProviderConfig`.** _Not needed._ The
  plugin never sends a password: Keycloak keeps the credentials, and a
  SCIM server cannot use its hashes. Read the field only if password
  sync becomes a feature.
- **`ETag` and `If-Match` on replaces.** _Done_ in 2.4.
  `replace-if-match=true` sends `If-Match` on each user and group PUT
  when the server has ETags. A `412` reads the resource, logs and counts
  the conflict (`keycloak_scim_conflicts_total`), and sends the PUT again.
- **`If-Match` on PATCH and `/Bulk`.** _Done_ in 2.5.
  `patch-if-match=true` sends `If-Match` on a user or group PATCH, and
  reads the resource when the answer has no version. A `/Bulk` operation
  sends `version`, and a `412` in it sends that user again on its own.
  The answer to a member PATCH gives the next version, so the plugin's
  own member change is not a conflict. 3.0 merged `replace-if-match` and
  `patch-if-match` into `if-match`, on by default.
- **`If-Match` on member PATCHes.** _Done_ in 3.0. A member PATCH and
  the more PATCHes of a large group send `If-Match` when
  `if-match` is on. A `412` reads the group and sends the same
  member change again with the new version.
- **A member PATCH answer with no version clears it.** _Open._ The next
  write then sends no `If-Match`. The plugin does not read the group
  for its version, because that read holds all its members. A read
  with `excludedAttributes=members` would fix it, if servers support
  that. A `/Bulk` answer with no version does the same.
- **A deactivate sends no `If-Match`.** _Open._ It also clears the
  version. A server change just before it is not seen as a conflict.
- **A choice to keep the server's change.** _Open, not planned for
  3.0._ On `412`, the
  Keycloak state always wins. A mode that keeps the server's change
  would need a way to tell an admin which resources differ, for example
  through the drift check.
- **PATCH only the changed user attributes.** _Done_ in 2.4.
  `users-patch-changed-only=true` stores a hash of each attribute of
  the last PATCH (no values), sends only the changed attributes, and
  removes the gone ones. A save that turns it on clears the old states.
- **A full sync that sends all attributes again.** _Done_ in 2.5. With
  `users-patch-changed-only`, a full sync clears the stored states of
  the component first, so each of its PATCHes is full and overwrites a
  server edit. A changed-users sync still sends only the changes.
- **Detect drift.** _Done_ in 2.2. `POST .../components/{id}/drift`
  pages through the server's `/Users` and `/Groups`, and reports server
  resources with a Keycloak `externalId` but no mapping, mappings whose
  server resource is gone, and groups whose members differ. It sets the
  `keycloak_scim_drift_resources` gauge.
- **Repair drift.** _Done_ in 2.3. `?repair=true` adopts unmapped
  resources, re-creates gone ones (only with a sorted list), drops gone
  mappings of removed resources, and sends groups whose members differ.
  The reconcile guard applies; `force=true` skips it.
- **Repair a server duplicate.** _Done_ in 2.5. When the mapped server
  resource is gone, the mapping moves to the unmapped copy. When both
  exist, `duplicates=delete` deletes the unmapped copy, inside the
  repair guard.
- **The repair runs inside the admin request.** _Done_ in 3.0.
  `?repair=true` starts the check and the repair in the background on
  the node that gets the request, and answers `202`. It takes the
  cluster lock of the timed drift check, so a second request gives
  `409`. The result goes to `lastDriftCheck` in the status. The repair
  writes outbox rows for the re-creates and the group sends. A
  duplicate delete has no outbox key, so the repair still sends it.
  The timed check now keys its lock by component: Keycloak's
  cluster-aware runner keyed it by class name, so the checks of all
  components shared one lock.
- **A long repair loses its lock.** _Open._ The repair holds the lock
  for at most one hour, so a node that stops in a repair does not block
  the next one for long. A repair that runs longer lets a timed check
  run next to it. The check is read-only, so this costs one more list
  of the server. The repair also runs in one database transaction, as
  it did inside the request.
- **Run the drift check in the background.** _Done_ in 2.3.
  `drift-check-interval-seconds` (0 or at least 300) runs the check on
  one node at that interval. The result goes to `lastDriftCheck` in the
  status endpoint. The endpoint still runs the check inside the request.
- **The timed drift check holds the server's ids in memory.** _Done_
  in 2.5 for a server that sorts its lists: the check merges the
  server's pages with pages of the mappings. When the two orders
  differ, it falls back to memory, with a note.
- **The drift check of a server that does not sort uses memory in
  proportion to its size.** _Done_ in 3.0. The check reads the
  server's list first, and sorts it in runs of at most 50,000 ids on
  disk. Then it merges the sorted runs with the mapping rows, and a
  repeated resource counts once. Pages without a sort can still skip a
  resource, so the note to run the check again stays.
- **The drift check opens one file for each run.** _Open._ A server
  with many millions of ids opens many files at once in the merge. A
  merge in levels would fix it.
- **The drift interval changes only on the node that saved it.**
  _Done_ in 2.5, for the drift check and the LDAP reconciler. Each
  node checks the SCIM components once a minute and schedules again a
  component whose schedule settings changed. A component that another
  node creates or removes is scheduled or stopped in the same way. It
  uses no cluster event: Keycloak already clears the realm cache on
  each node when a component changes.
- **Drift when the group list has no members.** _Done_ in 2.3. When
  the group list leaves out `members`, the check reads each mapped group
  by id, one request each.

- **SCIM `/Bulk` batching.** _Partly done._ User creates from a
  federation sync can use `/Bulk` (opt-in, `users-bulk-create`; see the
  README). The user replaces of a SCIM sync use `/Bulk` too
  (`users-bulk-replace`), and so do the reconciler's user and group
  removals (`users-bulk-delete`, `groups-bulk-delete`). These three are
  on by default since 3.0. Every other change still sends one HTTP
  request.
- **A `/Bulk` refusal other than 404, 405 or 501 is not kept.** _Open._
  A server that refuses `/Bulk` with, for example, `400`, `401` or
  `403` gets one refused `/Bulk` request for each batch, and then one
  request per user. Only `404`, `405` and `501` mark the component as
  "no `/Bulk`" for one hour. Since 3.0 turned on `users-bulk-replace`
  and the bulk removals by default, more servers see this. Such a
  server needs `bulk.supported: false` in its `/ServiceProviderConfig`,
  or the settings set to `false`.
- **`/Bulk` replaces are slower on a server with low latency.** _Open._
  The sweep in the README measured bulk creates: at a round trip of
  5 ms, `/Bulk` was slower than one request per user. Replaces are
  likely the same. Since 3.0, `users-bulk-replace` is on by default, so
  a local server can get a slower sync. Measure the replaces, and
  document a threshold.
- **Adopt an existing server user or group on a create `409`.** _Done._
  A user create that gets `409` looks up the server user by `externalId`
  (and by `userName` with
  `users-adopt-on-conflict=external-id-or-username`). It adopts one
  match that no other user owns, saves the mapping and sends a replace.
  This covers the single path and a `409` operation in a `/Bulk` create.
  A group create does the same with `groups-adopt-on-conflict` (second
  lookup by `displayName`), and sends the group with all its members.

## Performance / observability

- **The changed sync sends a whole group in one PATCH.** _Done in 2.1._
  With `groups-update-method=patch`, a sync splits the send by
  `groups-patch-batch-size`. The first PATCH replaces the members with
  the first batch. Each next PATCH adds one more batch. Until the last
  PATCH, the server has only part of the members. A failed PATCH leaves
  the group hash unchanged, so the next sync sends the group again. See
  [Large group migration](performance.md#large-group-migration-20).
- **A group create sends all members in one POST.** _Done_ in 2.4 for
  `groups-update-method=patch`: the POST of a create or a re-create
  holds at most `groups-patch-batch-size` members, and PATCH `add`
  requests send the rest.
- **A `put` server gets the whole member list in one request.** _Open._
  With `groups-update-method=put`, a create and a replace still send
  every member at once. Splitting needs PATCH.
- **The role refresh is not in the pending work.** _Done in 2.1._
  `keycloak_scim_async_pending` now counts a running role refresh. So a
  sync that starts after the gauge reads zero is not refused. A refused
  sync is not silent: the admin API returns `ignored: true` with the
  status "Synchronization ignored as it's already in progress", and the
  node logs a WARN.
- **The pending gauge is per node.** _Done_ in 2.1, through the status
  endpoint. The endpoint reads the lease from the database, so a role
  refresh or a sync on another node shows on each node. A script that
  starts a sync should check the status for a held lease first. The
  gauge itself stays per node.
- **A status endpoint for each component.** _Done_ in 2.1.
  `GET .../components/{id}/status` returns the lease, the time and
  result of the last sync and reconcile (from the database), and, for
  the node that answers, the pending work, the role refresh state, and
  the `/ServiceProviderConfig` fields it read. 3.0 shows the newest read
  of any node, from the database.
- **Pending work for each component.** _Done_ in 2.5. The status shows
  `pendingComponentWork` next to the node total. It is still the work
  of the node that answers. 3.0 replaced both with the `outbox` part,
  from the database, so each node gives the same values.
- **The status shows one node's `/ServiceProviderConfig`.** _Done_ in
  3.0. Each read goes to the `SCIM_SYNC_LEASE` row, and the status
  shows the newest read of any node, with its time. Each node still
  reads and uses the document on its own. So for up to one hour after
  the server changes it, a node can use older fields than the status
  shows.
- **The status does not store the last role refresh.** _Done_ in 2.5.
  `lastRoleRefresh` comes from the database, as `lastSync` does.
- **Test the connection.** _Done_ in 2.2.
  `POST .../components/{id}/test-connection` sends one request with
  auth to `/ServiceProviderConfig`. It says what failed (`config`,
  `url`, `connect`, `tls`, `timeout`, `auth`, `server`, `content`) and
  shows the fields that the plugin reads.
- **Test the connection before a save.** _Done_ in 2.3 for the admin
  API: a body with `config` replaces saved settings for one test. It
  needs `manage-realm`. A new URL needs the secrets again.
- **A "Test connection" button in the admin console.** _Done_ in 3.0
  as the check box "Connection: test on save"
  (`test-connection-on-save`). The save runs the test with the settings
  in the form, and a failed test stops the save. The console has no
  button for a plugin: the UI extension SPIs need the experimental
  feature `declarative-ui`. See
  [the design](design/2027-01-01-test-connection-button-design.md).
- **The console does not show a good test's result.** _Open._ A good
  test saves and shows "saved", not the server's
  `/ServiceProviderConfig` fields. A fix needs a console button, which
  needs `declarative-ui` to leave experimental.
- **Keycloak formats a save error with `MessageFormat`.** _Open._
  A check message with `'` loses the quote, and a message with `{`
  can fail the save with a 500. Some checks put the bad value in the
  message, in quotes. A fix passes the value as a message parameter,
  as the test on save does.
- **The test does not check the write path.** _Partly done_ in 2.3: the
  test also sends `GET /Users?count=1`, so a credential that may not
  read users fails. A server can still allow reads and refuse writes.
  The test does not write, because a write would change the server.
- **Send one user or group now.** _Done_ in 2.2.
  `POST .../components/{id}/users/{userId}/send` and
  `.../groups/{groupId}/send` send a create or a replace at once, and
  return the mapping: the remote id, the body hash, and the deactivate
  flag. A failed send gives `502` with the server's answer.
- **Send now on every component at once.** _Done_ in 2.3.
  `POST .../scim/users/{userId}/send` and `.../scim/groups/{groupId}/send`
  send to each enabled SCIM component of the realm, and report each
  result.
- **Coalescing across the cluster.** _Done_ in 3.0. The membership
  changes of all nodes go into the outbox, and the node that holds the
  component's lease sends them. `ScimGroupCoalesceClusterIT` checks that
  opposite changes on two nodes converge with no changed sync.
- **Redundant per-sync membership re-assertions (federated re-import
  loop).** _Done/Fixed._ `GroupAdapter.apply(GroupModel)` used to list
  a federated group's members during membership provisioning, through
  `getGroupMembersStream`. On a federated `groupOfNames`, this
  re-imported every member, which re-fired `onImportUserFromLDAP`,
  which re-dispatched, causing unbounded recursion (measured: 2,776
  invocations and 1,388 member-add PATCHes for a 2-member group, per
  sync). The fix provisions groups without members:
  `GroupAdapter.applyForProvisioning` sets only the ID, `displayName`,
  and `scim-skip`. `ensureGroupMembership` now calls this instead of
  the member-enumerating `create`/`apply`. Re-measured: 2 invocations
  and about 1 PATCH per 2-member sync, with zero re-import recursion
  on `scim-dispatch` threads, on the default `groups-update-method=patch`
  path. A separate *steady-state* per-sync re-assertion remained
  after the loop fix: additions re-asserted one ADD per member per
  group on every sync (measured at +1 ADD per member per sync, since
  Keycloak re-fires `onImportUserFromLDAP` for unchanged users). This
  is **also now eliminated**: additions are delta-driven against the
  federated-storage propagated-group set, so a no-change re-import
  sends zero PATCHes
  (`ScimLdapStorageMapperTest.noMembershipChangeEmitsNoScimCalls`,
  `ScimLdapGroupMembershipIT.unchangedResyncSendsNoRedundantMemberPatches`).
  **`groups-update-method=put` residual: handled.** Inspection confirmed
  that on that non-default path, both add and remove fall back to a
  full `replace` (`GroupAdapter.apply(GroupModel)` calling
  `getGroupMembersStream`), which re-imports the federated group's
  members, the same loop. A full member-list PUT *inherently* needs
  the member list. The member-less fix used for `groups-update-method=patch`
  does not apply here, and deriving the list without
  `getGroupMembersStream` costs O(mapped users) per group. So
  federated group-membership propagation is **gated on
  `groups-update-method=patch`**: the `SCOPE_GROUP` worker does nothing when
  `ScimClient.isGroupMembershipDeltaEnabled()` is false, so the loop
  cannot happen. The admin `GROUP_MEMBERSHIP`-event path shares the
  same `replace` fallback, so `patchGroupMembership` also skips it for
  a **federated** group when `groups-update-method=put` (detected through
  `StorageId.isLocalStorage(group.getId())`). Local groups still
  `replace` as before, since their members are already local and do
  not re-import. The rare cost is that with `groups-update-method=put`, a
  federated group's memberships do not propagate. This is documented
  in [`docs/ldap-federation-support.md`](ldap-federation-support.md).
  Verified by
  `ScimLdapStorageMapperTest.skipsEntirelyWhenGroupPatchOpDisabled` and
  `EnsureGroupMembershipTest.groupPatchOpOff_federatedGroup_skipsReplace`
  (local groups still replace, per
  `groupPatchOpOff_localGroup_stillReplaces`).
- **Concurrent group provisioning double-POST.** _Fixed
  (cluster-safe)._ When several members of a not-yet-provisioned group
  were imported at the same time, each worker, in its own transaction,
  queried the mapping, found none, and POSTed `/Groups` before any of
  them saved. This was a check-then-act race. Against a non-deduping
  server, it creates duplicate SCIM groups and a duplicate mapping: a
  primary-key collision that rolls back the worker, or a
  `NonUniqueResultException` on a later add. This surfaced sharply
  once delta-driven additions removed the per-sync re-assertion that
  had *masked* the resulting non-convergence. **Fix:**
  `ScimClient.provisionGroupForMembership` does a lock-free pre-check.
  Then, only when the mapping is absent, it takes a **pessimistic
  database lock**: `SELECT ... FOR UPDATE` on a single seeded row, in
  a dedicated `SCIM_PROVISION_LOCK` table (`ScimProvisionLock`),
  through the worker's own `EntityManager`
  (`LockModeType.PESSIMISTIC_WRITE`). It then re-checks, and POSTs and
  saves the mapping in that same transaction. The lock is held until
  the transaction commits, so it serializes provisioners **across
  cluster nodes**. The next worker to acquire it sees the winner's
  committed mapping, and skips. This gives exactly one POST and one
  mapping, regardless of the server's dedup behavior. A single lock
  row, rather than one per group, means a worker holds at most one
  provisioning lock, so there is no lock-ordering deadlock. The cost
  is that concurrent *first-time* provisioning serializes. This is
  bounded: it lasts only until each distinct group is provisioned
  once, and steady-state or already-mapped groups never lock. A
  nested transaction was tried first and rejected: Keycloak's Quarkus
  runtime does not give a freshly nested session a JPA
  `EntityManagerFactory` from an async worker thread, which caused an
  NPE. Verified by
  `ScimLdapGroupMembershipIT.concurrentFirstProvisioningPostsGroupExactlyOnce`
  (exactly one `POST /Groups` under a non-deduping always-201 stub,
  which holds only if the database lock serialized the provisioners
  and the winner's commit-on-release made the mapping visible to the
  loser).
- **Perf-rig sibling container.** The Testcontainers, Keycloak, and
  WireMock setup routes SCIM traffic through an SSH tunnel
  (`host.testcontainers.internal`), adding about 25 to 30 ms per
  request to the per-request numbers in
  [`docs/performance.md`](performance.md). Moving WireMock to a
  sibling container on Keycloak's Docker network would make the
  published numbers reflect real network cost. This does not affect
  production.

## Test gaps (1.x scope)

Coverage that did not make the bar for 1.0.0, but is reasonable to
add:

- **Persistence across Keycloak restart.** _Done_ in 2.5.
  `ScimRestartIT`: a second Keycloak on the same database, after the
  first one stops, updates and deletes the same server user, and shows
  the sync result of the first one.
- **Concurrent admin operations against the same component.** _Done_ in
  2.5. `ScimConcurrentAdminIT`: a full sync while admins create and
  update users, and two admins that update the same user, end with the
  Keycloak values on scim2-server. It found that overlapping changes to
  one user can arrive out of order (see Resilience).
- **LDAP-side auth failures.** _Done_ in 2.5.
  `ScimLdapAuthFailureIT`: a wrong user password, and a wrong bind
  credential for a sync, a read and a login, send no SCIM change, and
  Keycloak keeps the user. The test uses `users-removal=delete`.
- **TLS certificate validation paths.** _Done_ in 2.5. `ScimTlsIT` runs
  a Keycloak that trusts two test certificates through
  `truststore-paths`. A trusted certificate for the host passes the test
  connection and sends the user. A trusted certificate for another host
  name, and a certificate that Keycloak does not trust, give the `tls`
  problem.
- **Long usernames / special-character payloads.** _Done_ in 2.5, in
  `ScimConformanceIT`. A 255-character user name with a `+` is adopted
  on `409` through a `userName` filter, with Unicode and an apostrophe
  in the name. A group name with quotes, a backslash, brackets and
  Unicode reaches the server as it is, a filter on it finds it, and the
  drift check is clean. Keycloak does not allow an apostrophe in a user
  name.
- **Tests against real SCIM servers.** _Partly done_ in 2.3.
  `ScimConformanceIT` runs on each CI run against scim2-server, an
  open-source server that checks each request against RFC 7643 and
  RFC 7644. It covers user create, replace, deactivate and delete, group
  member PATCH (which this server answers with `204` and no body),
  adopt on `409` by `userName`, a `/Bulk` create from an LDAP sync, and
  a clean drift check. It found that a `/Bulk` create saved no mapping
  when the server gave the result only as `location`, as the RFC does.
  2.4 adds `If-Match` and `412`, a PATCH of only the changed attributes,
  a group create in batches, a full sync with `/Bulk` replaces, a
  reconcile with `/Bulk` user and group deletes, and a sync that sends
  an empty member list as a `remove`. Open: other open-source servers.

## Code quality

- **Split `ScimClient` again.** _Done_ in 3.0. It grew back to about
  1,900 lines in 2.3 to 2.5. The replace path (If-Match and the 412
  handling, the PATCH diff, the chain of group PATCHes, the re-create
  after a 404, and the stored version) moved to `ScimReplace` (about 500
  lines). The adopt on 409 moved to `ScimAdoption` (about 180 lines).
  `ScimClient` now has about 1,310 lines.
- **Split `ScimClient` further.** _Done_ in 2.2. The retry policy moved
  to `ScimRetryPolicy`, the /Bulk work to `ScimBulkOps`, the import to
  `ScimImporter`, and group membership to `ScimMembership`. `ScimClient`
  now has about 1,640 lines. The auth and header concern was extracted
  into `ScimAuthHeaders` in 1.0.2 ([#25]).

  _Done in 1.0.2:_ adapter instantiation no longer uses reflection.
  `getAdapter(Class)` was replaced by the `AdapterFactory` functional
  interface, invoked through constructor references ([#25]).

[#25]: https://github.com/pelotech/keycloak-scim/issues/25
