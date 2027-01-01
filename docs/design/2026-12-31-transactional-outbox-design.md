# Transactional outbox for SCIM changes

**Status:** approved design
**Date:** 2026-12-31
**Release:** 3.0 (breaking)
**Database:** PostgreSQL. The SQL stays plain, but only PostgreSQL is
tuned and tested.

## Problem

Today a Keycloak change reaches the SCIM server by one of four paths:

1. **Inside the request, before the commit.** Admin events and user
   events (`ScimDispatcher.run`). A person waits for the SCIM call. With
   `admin-on-failure=undo-change` or `undo-if-temporary`, a failed send
   rolls back the Keycloak change.
2. **On the worker pool, after the commit.** Internal events, brokered
   logins, and the LDAP mapper (`runAsync`, `PendingChanges`,
   `submitToComponents`). The tasks wait in a bounded in-memory queue.
3. **The bulk lane.** LDAP user creates with `users-bulk-create`
   (`ScimBulkLane`). A second bounded in-memory queue.
4. **The group lane.** Membership changes with `groups-coalesce-seconds`
   (`ScimGroupLane`). A third set of bounded in-memory queues.

This causes these problems:

- **A crash loses work.** A change in a queue, or in flight, is gone when
  the node stops without its drain. The shutdown drain
  (`shutdown-drain-seconds`) helps only with a clean stop, and only for
  its time limit. The next changed-users sync repairs users, not groups.
- **The work is per node.** The status shows the pending work of the node
  that answers. Coalescing sees only the changes of one node.
- **Two admin changes to one user can arrive out of order.** The send
  happens before the commit, so the server can get the older value last
  (`ScimConcurrentAdminIT`).
- **A failed send is only a log line.** No admin can see it or try it
  again, except through a later sync.
- **A slow server blocks Keycloak.** A full queue blocks the producer
  (back-pressure), and an admin request waits for each SCIM call.
- **Much code does one job.** Three queue types, the back-pressure policy,
  the drain, the pending counters, and `PendingChanges` with its marks
  (`userSent`, `membershipSent`, `handledByLdap`) so that one change is
  not sent twice.

## Decision

Each Keycloak change writes one row to an outbox table, in the
transaction of the change. Workers send from the table after the commit.
The four paths become one.

### What a row holds

A row holds the intent, not the body. The worker reads the current
Keycloak state when it sends. This is what the group lane does today.

Table `SCIM_OUTBOX`:

| Column | Type | Meaning |
| --- | --- | --- |
| `ID` | `BIGINT` | Primary key, from a sequence |
| `REALM_ID` | `VARCHAR(36)` | |
| `COMPONENT_ID` | `VARCHAR(36)` | The SCIM component |
| `TYPE` | `VARCHAR(16)` | `User`, `Group`, or `Members` |
| `RESOURCE_ID` | `VARCHAR(36)` | The Keycloak user or group id |
| `OP` | `VARCHAR(16)` | User and Group: `create`, `replace`, `replace-only`, `if-changed`, or `delete`. Members: `add` or `remove` |
| `MEMBER_ID` | `VARCHAR(36)`, nullable | For `Members`: the user id |
| `CREATED_AT` | `BIGINT` | Epoch milliseconds |
| `ATTEMPTS` | `INTEGER` | Failed sends so far |
| `NEXT_AT` | `BIGINT` | Epoch milliseconds of the next try |
| `LAST_ERROR` | `VARCHAR(1024)`, nullable | The last failure, cut to length |
| `STATE` | `VARCHAR(8)` | `ready` or `failed` |

`ID` comes from the sequence `SCIM_OUTBOX_SEQ` with an allocation size
of 1, so that the id order is the insert order. The sender keeps the
order of the membership changes of one group, which an LDAP group needs.

Indexes:

- `(COMPONENT_ID, STATE, NEXT_AT)`, for the sender and for the status.
- `(COMPONENT_ID, TYPE, RESOURCE_ID)`, for the rows of one resource:
  compaction after each failed send, and a retry of one resource.
  Without it, each failure during an outage would read all rows of the
  component.

The table is append-only for producers. A producer only inserts, so a
change never gets a unique-key conflict. On PostgreSQL, a conflict would
abort the Keycloak transaction, and the admin's change would fail.

### The key of a resource

`(COMPONENT_ID, TYPE, RESOURCE_ID)` is the key. The worker collapses all
ready rows of one key into one send:

- A `delete` row wins. Keycloak ids are UUIDs, and a deleted id does not
  come back.
- Otherwise, the rows become one create or replace, from the current
  state, with the strongest op of the rows:
  - `create`: create when there is no mapping, else replace (an admin
    create).
  - `replace`: replace, and create only when the component allows a
    create on update (an admin update).
  - `replace-only`: replace, and never create (a membership remove).
  - `if-changed`: replace only when the SCIM body changed since the last
    send (a brokered login).

  These are the three send modes of `PendingChanges` today, and the
  create of an admin event.
- `Members` rows become one membership PATCH, from the current database
  state of those members (`ScimClient.sendMembershipBatch`).

So coalescing is not a feature any more. It is how the worker reads the
table, and it works across the cluster.

### Who sends: one lease for each component

Only one node sends the rows of one component at a time. Inside that
node, one thread sends one key. So two sends of one key never overlap,
and the order problem goes away: each send reads the state after all
commits before it.

- The lease is two new columns on the existing `SCIM_SYNC_LEASE` row of
  the component: `OUTBOX_HOLDER` and `OUTBOX_RENEWED_AT`. It uses the
  rules of the sync lease (see `2026-09-25-sync-lease-design.md`): a
  heartbeat each 30 s, a stale time, and a holder that stops on its own
  when it cannot renew. It is a lease of its own, not the sync lease, so
  a sync and the outbox can run at the same time, as today.
- Each node tries to take the free or stale leases. Different
  components can have different holders, so the work of many components
  spreads over the nodes.
- Inside the holder, key `k` goes to worker thread
  `hash(k) mod dispatch-threads`.

One node sends all of one component. This is decided. Today each node uses at most
`http-max-concurrent` (default 32) connections, and the SCIM server is
often the limit, so one node is expected to be enough. If the perf test
shows that it is not, the component can later be split into buckets of
keys, each with its own lease. The table does not need to change for
that.

### The worker loop

For each component whose lease its node holds, a worker:

1. Reads at most 100 ready rows with `NEXT_AT <= now`, oldest first.
2. Groups them by key. Each key waits at least `groups-coalesce-seconds`
   after its oldest `Members` row, as the group lane does today.
3. Sends each key, in three steps, each after the one before it ends:
   user and group creates and replaces, then membership changes, then
   deletes. So a membership PATCH finds the mapping of a user that the
   same pass created. User creates of one component with
   `users-bulk-create` go in `/Bulk` requests, as the bulk lane does
   today.
4. On success, deletes the rows of the key that it read (by `ID`). A row
   that a producer inserted during the send stays, so the next pass sends
   again, with the newest state. It also deletes the older rows of the key
   that the send covers, such as a row that waits for its backoff. A delete
   covers all older rows. An upsert covers the older upserts of the same or
   a weaker op. A member send covers the older rows of the same members. Without this, an older member add is sent after
   a newer remove. A group whose members come from LDAP sends each change
   in order, so it would put the member back.
5. On failure, sets `ATTEMPTS + 1`, `LAST_ERROR`, and `NEXT_AT` with
   exponential backoff, or the server's `Retry-After`. A `Retry-After`
   pauses all keys of that component, not only one call.
   After 10 failed sends, the state is `failed`.

A send uses the retry policy of a sync page: three tries, and a
`Retry-After` of at most 5 s inside the call. The outbox backoff does
the longer waits, so a worker thread does not sleep for up to 30 s on
one call, as the lanes did. The batch size and the number of tries are
constants, not settings.

A commit on this node wakes its own worker, if this node holds the
lease. Otherwise the holder polls: each second while it finds rows, and
up to each 5 s while the table of its components is empty. So the delay
after a commit is short on the holder, and at most about 5 s on the
other nodes of a quiet cluster.

### Delivery

Delivery is at least once. A node can crash after the send and before
the delete, and the next holder sends the key again. This is safe:

- A replace or a membership PATCH sends the current state again.
- A create that already reached the server gets `409`, and adopts the
  server resource by `externalId` (`users-adopt-on-conflict` and
  `groups-adopt-on-conflict`, on by default since 2.4). With the setting
  `off`, the second create fails, and the row becomes `failed`.
- A delete that already happened gets `404`, which counts as done.

### What an admin sees

- The status route shows `outbox.ready`, `outbox.failed`, and
  `outbox.oldestAgeSeconds` for the component, from the database. So
  each node shows the same values for the whole cluster. This replaces
  `pendingAsyncWork` and `pendingComponentWork`.
- `GET .../components/{id}/outbox/failed?first=&max=` lists failed rows
  with their errors.
- `POST .../components/{id}/outbox/retry` sets the failed rows back to
  ready. `?type=&resourceId=` retries one resource.
- Metrics: `keycloak_scim_outbox_rows{state}` and
  `keycloak_scim_outbox_oldest_age_seconds`, from one query, at most
  each 10 s.

### Bounded memory and load

- A producer only inserts one row. It never blocks and keeps nothing in
  memory. The back-pressure code goes away.
- A worker holds at most `outbox-batch-size` rows, and one batch of
  sends, for each thread.
- While the server is down, the table grows by one row for each change.
  The worker compacts each key it cannot send: it keeps one `delete`
  row if there is one, else one row with the strongest op, and deletes
  the rest. Each state is compacted on its own, so that a new ready row
  never goes away behind a failed one. For a
  `Members` key, it keeps one row for each member. So the table size is
  at most about the number of changed resources and memberships, not the
  number of changes.
- The worst case is a long outage during a large LDAP sync: one row for
  each user, for example 100,000 rows of about 300 bytes, which is
  30 MB in the database, and no heap.
- Compaction also applies to `failed` rows, so that retries during a
  long outage cannot grow the table without a limit.

### Database load (PostgreSQL)

These are estimates. The perf test must confirm them.

For each change:

- One insert of about 300 bytes, and two index entries, in the Keycloak
  transaction. Keycloak itself writes many rows for one user change.
- One delete after the send. The worker deletes by `ID` in batches, one
  statement for each batch.
- One select for each batch of up to 100 rows.
- The writes of a send today (the mapping row, the body hash, the
  version) do not change.

So the outbox adds about two small writes for each change.

When nothing changes, only the holder reads: one indexed query for all
its components, each 1 to 5 s, and one lease renewal each 30 s for each
component.

The load gets lower in one place. Today an admin change sends inside
the request, so its transaction and its connection stay open during the
HTTP call, which is seconds against a slow server. With the outbox, the
admin transaction commits at once. Only the worker threads of the
holder (`dispatch-threads`, default 8) hold a connection during a send,
as the async workers do today.

Concerns:

- **Dead rows.** A queue table with many inserts and deletes leaves dead
  rows. The default autovacuum starts at 20% of the table plus 50 rows,
  so on a table that grows to 100,000 rows and then empties, it can lag.
  A PostgreSQL change set sets table storage parameters:
  `autovacuum_vacuum_scale_factor = 0`,
  `autovacuum_vacuum_threshold = 1000`, and the same for analyze. So
  vacuum starts after a fixed number of dead rows, whatever the size.
- **Index bloat.** After a large sync, the index can stay large after the
  rows are gone. Vacuum makes the space free for new entries, but does
  not shrink the file. The upgrade guide says how to run
  `REINDEX TABLE CONCURRENTLY` if that matters.
- **A large LDAP sync.** 100,000 users give 100,000 more inserts for each
  SCIM component, in Keycloak's import transactions. The estimate is 5
  to 10% more sync time. The perf test measures it.
- **Status and metrics.** `COUNT` and `MIN(CREATED_AT)` use the index, at
  most once each 10 s. On a very large table the count still reads the
  index.

Not chosen: `LISTEN`/`NOTIFY` to wake the holder on another node. It
needs a connection that stays open outside the Keycloak pool. The poll
is simpler, and a delay of up to 5 s is acceptable for a background
send.

## What goes away

- `ScimBulkLane`, `ScimGroupLane`, `BlockingPolicy`,
  `BackpressureSupport`, `ComponentCounter`, the dispatch executor, and
  the shutdown drain. The reconciler keeps a small pool of
  `dispatch-threads` threads for its parallel deletes.
- The `PendingChanges` marks `userSent` and `membershipSent`. One change
  is one row, and the key collapses duplicates. `handledByLdap` stays:
  the LDAP mapper writes an `LdapGroups` row for each imported user,
  keyed by the user. Its send compares the user's groups with the
  groups sent before, and sends the difference, as the mapper did
  before. The membership events of the import have other keys (the
  groups), so the mark keeps them from being sent a second time.
- Node options: `dispatch-queue-capacity`, `dispatch-block-warn-seconds`,
  `bulk-drain-size`, `shutdown-drain-seconds`. `dispatch-threads` stays,
  as the number of worker threads.
- Metrics: `keycloak_scim_async_pending` and
  `keycloak_scim_backpressure_warnings_total`. The second goes with the
  queues. The first stays, next to the outbox metrics: it also counts
  the running role refreshes, which a wait for an idle node needs.

## What does not change

- The sync (full, changed users, role refresh), the drift check, the
  reconciler, and the repair send inline, as today. They have their own
  lease, page budget, and result counts.
- "Send now" (`.../users/{id}/send`) sends inside the request, because
  the admin asks for the result.
- `sync-on-failure` applies to syncs only, as today.

## Upgrade from 2.x

- A Liquibase change set adds `SCIM_OUTBOX` and the two lease columns.
  A second change set, for PostgreSQL only, sets the autovacuum
  parameters.
- 2.x nodes drain their queues at shutdown. A rolling upgrade from 2.x to
  3.0 can mix nodes: a 2.x node sends from memory, and a 3.0 node from
  the table. Each sends the current state, so the result is the same.
- The upgrade guide tells admins to run one changed-users sync after the
  last 2.x node stops, as today after a crash.

## Tests

- Unit: the collapse rules for each mix of rows, the key-to-thread
  split, backoff and `Retry-After`, and the compaction.
- IT, one node: a change is sent after commit. A rollback sends nothing.
  A failed send becomes `failed` and the retry route sends it.
- IT, two nodes (the `ScimScheduleClusterIT` setup): a node that stops
  with rows gives its leases to the other node, which sends them.
  Membership changes on both nodes for one group go in one PATCH.
- `ScimConcurrentAdminIT`: the last value always wins. The test then
  asserts this, and the note about the order goes away.
- The existing ITs wait for an empty outbox instead of
  `pendingAsyncWork() == 0`.
- Perf, on PostgreSQL: a 10,000-user LDAP sync with the server stopped,
  then started. Measure the inserts per second, the time the outbox adds
  to the sync, the table and index size after the sync and after
  vacuum, the heap, the time to empty the table, and the admin request
  latency before and after.

## Decisions

1. **`admin-on-failure=undo-change` and `undo-if-temporary` are removed
   in 3.0.** A send after the commit cannot undo the commit. A failed
   send is a `failed` row that an admin sees in the status and sends
   again with the retry route. Only `keep-change` is left, so the
   `admin-on-failure` setting itself is removed. So is the rule that
   `users-bulk-create` cannot be used with an undo value. A component
   saved with an undo value logs a WARN at startup, and the upgrade
   guide names the change. This is a breaking change.
2. **The admin request does not wait for the SCIM call.** An admin who
   saves a user sees success before the server has the change. The
   status and the failed list show what happened. "Send now" still
   sends inside the request and returns the result.
3. **No cap on the table during an outage.** Compaction keeps about one
   row for each changed resource and membership. The table grows until
   the server is back.
4. **One node sends all of one component.** Buckets of keys come only
   if a perf test shows a need.
