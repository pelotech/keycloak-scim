# Upgrading to 3.0

Version 3.0 has breaking changes. Read this page before you upgrade from
2.x. It lists each change and what you must do. The details are in the
linked pages.

If you upgrade from 1.11 or earlier, read
[Upgrading to 2.0](upgrading-to-2.0.md) first.

## Before you upgrade

1. **Find the components that undo admin changes.** Look for
   `admin-on-failure` with `undo-change` or `undo-if-temporary` in realm
   JSON, Terraform, and scripts. 3.0 removed the setting. See
   [admin-on-failure is removed](#admin-on-failure-is-removed).
2. **Find the scripts that read the SCIM server right after an admin
   call.** The admin call now returns before the SCIM server has the
   change. See [Admin changes are sent after the commit](#admin-changes-are-sent-after-the-commit).
3. **Find the removed node options.** Look for `dispatch-queue-capacity`,
   `dispatch-block-warn-seconds`, `bulk-drain-size`, and
   `shutdown-drain-seconds` in `keycloak.conf`, the command line, and
   environment variables, and the `-D` properties
   `scim.dispatch.queueCapacity` and `scim.dispatch.blockWarnMs`. See
   [The in-memory queues are removed](#the-in-memory-queues-are-removed).
4. **Find the tools that read the status route.** `node.pendingAsyncWork`
   and `node.pendingComponentWork` are removed, and
   `node.serviceProviderConfig` moved to `serviceProviderConfig`. See
   [The status shows the outbox](#the-status-shows-the-outbox).
5. **Save each component that still has the keys from before 2.0.**
   3.0 does not read them. A component that a 2.x node started with, or
   saved, has the new keys. To check, look for a SCIM component without
   `users-enabled` or `groups-enabled` in the realm JSON. Start it on 2.x,
   or save it on 2.x. Also change realm JSON, Terraform, and scripts to
   the new keys. See
   [The setting keys from before 2.0 are removed](#the-setting-keys-from-before-20-are-removed).
6. **Replace the removed `-D` properties.** Look for
   `scim.dispatch.threads`, `scim.http.maxConcurrent`,
   `scim.roles.refreshDelaySeconds`, and `scim.dispatch.bulkBatchSize`
   in `JAVA_OPTS` and `JAVA_OPTS_APPEND`. See
   [The old -D properties are removed](#the-old--d-properties-are-removed).
7. **Find the tools that read `usersToRemove` or `groupsToRemove`** in a
   reconcile dry run. See
   [The dry run has no full ID lists](#the-dry-run-has-no-full-id-lists).
8. **Check the defaults that changed.** Five settings are on by
   default now. A component that does not store a setting gets the new
   behavior. See [Defaults that changed](#defaults-that-changed).
9. **Rename `replace-if-match` and `patch-if-match`** to `if-match` in
   realm JSON, Terraform, and scripts. See
   [If-Match is one setting](#if-match-is-one-setting).
10. **Find the scripts that call the drift route with `repair=true`.**
   The route now answers `202` at once, and the result goes to the
   status route. See
   [The drift repair runs in the background](#the-drift-repair-runs-in-the-background).
11. **Upgrade all nodes together.** A 2.x node sends admin changes inside
   the request, and a 3.0 node writes them to the outbox. With both
   versions on one database, the two paths can send one user in the
   wrong order.

## After you upgrade

1. Check the Keycloak log for a `WARN` that names a SCIM component and
   `admin-on-failure`. Each such component asked for an undo. Remove the
   key from your realm JSON and Terraform.
2. Check the log for a `WARN` that names a removed node option or `-D`
   property. Remove it from the node configuration.
3. Check the log for a `WARN` that names a SCIM component with the
   setting keys from before 2.0. Enter the settings of that component
   again in the admin console, and save it.
4. Check the log for an `INFO` that names a SCIM component and
   `if-match`. Each one tells the value that the startup move stored.
5. Run one changed users sync. A 2.x node that stopped without its
   shutdown drain can have lost changes that it had in memory.

## The outbox

The first start of 3.0 adds the table `SCIM_OUTBOX`, its sequence, and
four columns on `SCIM_SYNC_LEASE`: two for the outbox lease, and two for
the stored `/ServiceProviderConfig` read. Keycloak's Liquibase runs the change
on its own. On PostgreSQL, the change also sets the autovacuum of the
table. See [The outbox](configuration.md#the-outbox).

A `429` or `503` answer with a `Retry-After` header now pauses all
outbox sends of the component for that time, at most 5 minutes.

A row becomes `failed` after 10 failed sends. After a transient failure
(a `429`, a `5xx` other than `501`, or no connection), it takes 298,
about one day. An operator sends `failed` rows again with the retry
route. See [Failed outbox rows](configuration.md#failed-outbox-rows).

After a very large backlog drains, the indexes of the table keep their
peak size. PostgreSQL reuses the pages. To give the space back, run
`REINDEX TABLE CONCURRENTLY scim_outbox;`. This does not block the
sender.

## Admin changes are sent after the commit

In 2.x, an admin or account change sent its SCIM request inside the
person's request, before the commit. In 3.0, the change goes into the
outbox in its transaction, and the outbox sends it after the commit.

- The admin call returns before the SCIM server has the change. On the
  node that holds the outbox lease of the component, the commit wakes
  the sender at once. On another node, the sender looks within 5 s.
- A failed send does not fail the admin call. The outbox tries again.
- A script that must know the SCIM result of one user or group can call
  [Send now](configuration.md#send-one-user-or-group-now). It sends at
  once and returns the mapping.

## admin-on-failure is removed

The setting could undo a Keycloak change when its send failed. A send
after the commit cannot undo the commit, so 3.0 removed the setting. The
plugin always keeps the Keycloak change.

- A stored `admin-on-failure` or `rollback-strategy` is ignored. At
  startup, the plugin logs one `WARN` for each component that asked for
  an undo.
- The save no longer rejects `users-bulk-create` or
  `groups-coalesce-seconds` together with an undo value.
- If the SCIM server must never miss a change, watch the outbox rows
  that wait. See [The outbox](configuration.md#the-outbox).

## The in-memory queues are removed

In 2.x, the LDAP mapper, bulk creates, and collected membership changes
used queues in the memory of each node. A node that crashed lost what
was in them. In 3.0, all of them write outbox rows in the Keycloak
transaction. So a stopping node has nothing to send first.

- The node options `dispatch-queue-capacity`,
  `dispatch-block-warn-seconds`, `bulk-drain-size`, and
  `shutdown-drain-seconds` are removed. A node that sets one logs a
  `WARN` at startup, and the value has no effect. So are the `-D`
  properties `scim.dispatch.queueCapacity` and
  `scim.dispatch.blockWarnMs`.
- `dispatch-threads` stays. It is the number of threads of the outbox
  sender.
- The metrics `keycloak_scim_bulk_queue_size`,
  `keycloak_scim_backpressure_warnings_total`, and
  `executor_*{name="scim-dispatch"}` are removed. Remove them from your
  dashboards and alerts.
- `users-bulk-batch-size` no longer has an upper limit on save. One
  outbox pass sends at most 100 creates of one component.
- With `users-bulk-create`, every user create in the outbox goes in
  `/Bulk` requests, also a user that an admin creates. A failed `/Bulk`
  request is tried again by the outbox, instead of waiting for the next
  sync.
- An LDAP import no longer blocks when the SCIM server is slow. It
  writes rows, and the table grows until the server catches up.

## The status shows the outbox

The status route (`GET .../scim/components/{id}/status`) has a new
`outbox` part: the `ready` and `failed` rows of the component, the age
of the oldest ready row, and the node that sends them. The database
gives the values, so each node gives the same answer.

- `node.pendingAsyncWork` and `node.pendingComponentWork` are removed.
  Use `outbox.ready`.
- `node.serviceProviderConfig` moved to the top level as
  `serviceProviderConfig`. It now shows the newest read of
  `/ServiceProviderConfig` by any node, from the database. `readAt`
  replaces `expiresAt`.
- New routes list the failed rows and send them again. See
  [Failed outbox rows](configuration.md#failed-outbox-rows).
- New metrics: `keycloak_scim_outbox_rows{state}` and
  `keycloak_scim_outbox_oldest_age_seconds`. Alert on failed rows, and
  on an oldest age that keeps rising.

## The setting keys from before 2.0 are removed

2.0 renamed the setting keys, and 2.x still read the old keys. 3.0 reads
only the new keys. See
[Upgrading the SCIM setting keys](upgrading-config-keys.md) for the old
and new names.

- On each start and each save, 2.x copied the old keys of a component
  to the new keys. So a component that ran on 2.x has the new keys.
- 3.0 does not copy. A component with only old keys uses the defaults:
  users and groups are off, and the auth method is `none`. At startup,
  the plugin logs one `WARN` for each such component.
- A create, an update, or a realm import with old keys does not move
  them. Keycloak stores the old keys and the plugin ignores them.
- The old keys that 2.x kept next to the new keys stay stored. The
  plugin ignores them.

## The old -D properties are removed

2.x read these JVM properties when the node option was not set. 3.0
does not read them.

| Removed -D property | Use instead |
| --- | --- |
| `scim.dispatch.threads` | node option `dispatch-threads` |
| `scim.http.maxConcurrent` | node option `http-max-concurrent` |
| `scim.roles.refreshDelaySeconds` | node option `role-refresh-delay-seconds` |
| `scim.dispatch.bulkBatchSize` | component setting `users-bulk-batch-size` |

A node that sets one logs one `WARN` at startup that names it. The value
has no effect. A component without `users-bulk-batch-size` now uses 20,
not the -D value. See [Node settings](configuration.md#node-settings).

## The dry run has no full ID lists

The reconcile dry run no longer returns `usersToRemove` and
`groupsToRemove`. After an LDAP outage, these lists could hold many
thousands of IDs. Use `usersToRemoveCount` and `groupsToRemoveCount`,
and the first 100 named items in `users` and `groups`. See
[Dry run](configuration.md#dry-run).

## Defaults that changed

These settings were off by default in 2.x. They proved safe, so 3.0
turns them on.

| Setting | 3.0 default | What changes |
|---|---|---|
| `if-match` | `true` | With a server that says `etag.supported=true`, a PUT or a PATCH sends `If-Match`. A server change gives a `412`, a WARN, and a count in `keycloak_scim_conflicts_total`, and the plugin sends the Keycloak state again. A PATCH whose answer has no version (for example `204`) costs one more `GET`. |
| `users-patch-changed-only` | `true` | With `users-update-method=patch`, a user PATCH sends only the attributes that changed. With `put`, nothing changes. |
| `users-bulk-replace` | `true` | A SCIM sync sends its user replaces in `/Bulk` requests. |
| `users-bulk-delete` | `true` | The reconciler sends its user removals in `/Bulk` requests. |
| `groups-bulk-delete` | `true` | The reconciler sends its group removals in `/Bulk` requests. |

- A stored `false` keeps the 2.x behavior. The admin console of 2.x
  often stored each switch, also a switch that you did not change. So a
  component that you made in the console can keep the 2.x behavior. A
  component from realm JSON, Terraform, or the REST API that leaves out
  a setting gets the new default.
- Each `/Bulk` path falls back to one request per user when the server
  says `bulk.supported: false`, or answers `/Bulk` with a `4xx` other
  than `429`, or a `501`. After `404`, `405` or `501`, the plugin skips
  `/Bulk` for one hour. After another `4xx`, it tries `/Bulk` again for
  each batch. A server that answers `/Bulk` with a `5xx` fails the batch.
  For such a server, set the three bulk settings to `false`.
- On a server with low latency, one request per user can be faster than
  `/Bulk`. See the `/Bulk` numbers in the README.
- With `if-match` on, a server edit to an attribute that Keycloak did
  not change gives a `412`, and the PATCH after it is full. So
  `users-patch-changed-only` no longer keeps such a server edit on a
  server with ETags. To keep it, set `if-match` to `false`.
- `users-bulk-create` stays off.

## If-Match is one setting

3.0 merged `replace-if-match` and `patch-if-match` into `if-match`. It
sends `If-Match` on a PUT and on a PATCH.

- At startup, each node moves the old keys of each component into
  `if-match`, and removes the old keys. The value is `true` if one old
  key was `true`, and `false` if each stored old key was `false`. A
  component that already has `if-match` keeps it. The plugin logs one
  `INFO` for each component that it moved.
- Until the move runs, the plugin reads the old keys in the same way.
- A save, and a realm import, of a component with the old keys also
  moves them.
- In realm JSON, Terraform, and scripts, use `if-match`. An old key
  there is moved again at the next save or startup.

## Member PATCHes send If-Match

With `if-match` on, a PATCH of group members now sends
`If-Match` too. A group that someone changed on the server gets one
`412`, one read, and the same member change again. The conflict counts
in `keycloak_scim_conflicts_total`. See [Changes made on the
server](configuration.md#changes-made-on-the-server).

## The drift repair runs in the background

`POST .../components/{componentId}/drift?repair=true` no longer runs the
repair inside the request. On a large server, that took minutes.

- The route starts the check and the repair in the background on the
  node that gets the request. It answers `202` at once, with
  `{"status": "started"}`.
- If a check or a repair of the component runs already, on any node,
  the route answers `409` and starts nothing. The timed drift check
  uses the same lock.
- The answer has no report. When the repair ends, `lastDriftCheck` in
  the status route shows its result. It starts with `repair done.`,
  `repair refused:`, or `repair failed:`. A refused repair no longer
  answers `409`, and a failed list no longer answers `502`.
- The repair writes the re-creates and the group sends to the outbox.
  The outbox sends them after the repair commits. The duplicate deletes
  are still sent by the repair.
- The `problems` list is gone. The log has a WARN line for each skipped
  or failed item.

Change your scripts: after the `202`, read the status route until
`lastDriftCheck` shows the repair. See
[Repair drift](configuration.md#repair-drift).
