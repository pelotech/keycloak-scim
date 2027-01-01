# Transactional outbox for SCIM changes

**Status:** draft design. The open questions at the end need a decision.
**Date:** 2026-12-31
**Release:** 3.0 (breaking)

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
| `ID` | `VARCHAR(36)` | Primary key, a random UUID |
| `REALM_ID` | `VARCHAR(36)` | |
| `COMPONENT_ID` | `VARCHAR(36)` | The SCIM component |
| `TYPE` | `VARCHAR(16)` | `User`, `Group`, or `Members` |
| `RESOURCE_ID` | `VARCHAR(36)` | The Keycloak user or group id |
| `OP` | `VARCHAR(16)` | `upsert`, `delete`, `add`, or `remove` |
| `MEMBER_ID` | `VARCHAR(36)`, nullable | For `Members`: the user id |
| `SHARD` | `INTEGER` | `hash(COMPONENT_ID, TYPE, RESOURCE_ID) mod 16` |
| `CREATED_AT` | `BIGINT` | Epoch milliseconds |
| `ATTEMPTS` | `INTEGER` | Failed sends so far |
| `NEXT_AT` | `BIGINT` | Epoch milliseconds of the next try |
| `LAST_ERROR` | `VARCHAR(1024)`, nullable | The last failure, cut to length |
| `STATE` | `VARCHAR(8)` | `ready` or `failed` |

Index: `(SHARD, STATE, NEXT_AT)` for the worker, and
`(COMPONENT_ID, STATE)` for the status.

The table is append-only for producers. A producer only inserts, so a
change never gets a unique-key conflict. On PostgreSQL, a conflict would
abort the Keycloak transaction, and the admin's change would fail.

### The key of a resource

`(COMPONENT_ID, TYPE, RESOURCE_ID)` is the key. The worker collapses all
ready rows of one key into one send:

- A `delete` row wins. Keycloak ids are UUIDs, and a deleted id does not
  come back.
- Otherwise, `upsert` rows become one create or replace, from the current
  state. The existing mapping decides between the two.
- `Members` rows become one membership PATCH, from the current database
  state of those members (`ScimClient.sendMembershipBatch`).

So coalescing is not a feature any more. It is how the worker reads the
table, and it works across the cluster.

### Who sends: shard leases

Only one node sends the rows of one shard at a time. So two sends of one
key never overlap, and the order problem goes away: each send reads the
state after all commits before it.

- Table `SCIM_OUTBOX_SHARD`: 16 rows, one for each shard, with
  `HOLDER`, `ACQUIRED_AT`, `RENEWED_AT`. It uses the rules of the sync
  lease (see `2026-09-25-sync-lease-design.md`): a heartbeat, a stale
  time, and a holder that stops on its own when it cannot renew.
- A node takes free or stale shards up to its fair part:
  `ceil(16 / live holders)`, where a live holder is one with a recent
  renewal. It gives back the shards over its part. So the shards spread
  over the nodes, and move to the others when a node stops.
- Inside a node, shard `s` goes to worker thread `s mod dispatch-threads`.
  One thread owns a shard, so the node keeps the order too.

The claim is a lease on a shard, not a lock on a row. It uses only plain
`UPDATE ... WHERE`, so it works on each database that Keycloak supports.
It does not need `SKIP LOCKED`.

### The worker loop

For each shard it holds, a worker:

1. Reads at most `outbox-batch-size` (default 100) ready rows with
   `NEXT_AT <= now`, oldest first.
2. Groups them by key. Each key waits at least `groups-coalesce-seconds`
   after its oldest `Members` row, as the group lane does today.
3. Sends each key. User creates of one component with `users-bulk-create`
   go in `/Bulk` requests, as the bulk lane does today.
4. On success, deletes the rows of the key that it read (by `ID`). A row
   that a producer inserted during the send stays, so the next pass sends
   again, with the newest state.
5. On failure, sets `ATTEMPTS + 1`, `LAST_ERROR`, and `NEXT_AT` with
   exponential backoff, or the server's `Retry-After`. A `Retry-After`
   pauses all keys of that component in the shard, not only one call.
   After `outbox-max-attempts` (default 10), the state is `failed`.

A commit on this node wakes its own worker for the shard, if it holds
it. Otherwise the worker polls each second. So the delay after a commit
is short on the owner node, and at most about one second on the others.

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
  ready. `?key=` retries one resource.
- Metrics: `keycloak_scim_outbox_rows{state}` and
  `keycloak_scim_outbox_oldest_age_seconds`, from one query, at most
  each 10 s.

### Bounded memory and load

- A producer only inserts one row. It never blocks and keeps nothing in
  memory. The back-pressure code goes away.
- A worker holds at most `outbox-batch-size` rows, and one batch of
  sends, for each thread.
- While the server is down, the table grows by one row for each change.
  The worker compacts each key it cannot send: it keeps the oldest
  `ready` row and any `delete` row, and deletes the rest. For a
  `Members` key, it keeps one row for each member. So the table size is
  at most about the number of changed resources and memberships, not the
  number of changes.
- The worst case is a long outage during a large LDAP sync: one row for
  each user, for example 100,000 rows of about 300 bytes, which is
  30 MB in the database, and no heap.

## What goes away

- `ScimBulkLane`, `ScimGroupLane`, `BlockingPolicy`,
  `BackpressureSupport`, `ComponentCounter`, the dispatch executor, and
  the shutdown drain.
- The `PendingChanges` marks (`userSent`, `membershipSent`,
  `handledByLdap`). One change is one row, and the key collapses
  duplicates.
- Node options: `dispatch-queue-capacity`, `dispatch-block-warn-seconds`,
  `bulk-drain-size`, `shutdown-drain-seconds`. `dispatch-threads` stays,
  as the number of worker threads.
- Metrics: `keycloak_scim_async_pending` and
  `keycloak_scim_backpressure_warnings_total`.

## What does not change

- The sync (full, changed users, role refresh), the drift check, the
  reconciler, and the repair send inline, as today. They have their own
  lease, page budget, and result counts.
- "Send now" (`.../users/{id}/send`) sends inside the request, because
  the admin asks for the result.
- `sync-on-failure` applies to syncs only, as today.

## Upgrade from 2.x

- A Liquibase change set adds the two tables and the 16 shard rows.
- 2.x nodes drain their queues at shutdown. A rolling upgrade from 2.x to
  3.0 can mix nodes: a 2.x node sends from memory, and a 3.0 node from
  the table. Each sends the current state, so the result is the same.
- The upgrade guide tells admins to run one changed-users sync after the
  last 2.x node stops, as today after a crash.

## Tests

- Unit: the collapse rules for each mix of rows, the fair part of the
  shards, backoff and `Retry-After`, and the compaction.
- IT, one node: a change is sent after commit. A rollback sends nothing.
  A failed send becomes `failed` and the retry route sends it.
- IT, two nodes (the `ScimScheduleClusterIT` setup): a node that stops
  with rows gives its shards to the other node, which sends them.
  Membership changes on both nodes for one group go in one PATCH.
- `ScimConcurrentAdminIT`: the last value always wins. The test then
  asserts this, and the note about the order goes away.
- The existing ITs wait for an empty outbox instead of
  `pendingAsyncWork() == 0`.
- Perf: a 10,000-user LDAP sync with the server stopped, then started.
  Check the table size, the heap, and the time to empty the table.

## Open questions

1. **`admin-on-failure=undo-change` and `undo-if-temporary`.** A send
   after the commit cannot undo the commit. The recommendation is to
   remove these two values in 3.0: a failed send is then a `failed` row
   that an admin sees and retries. The other choice is to keep the
   inline send for components with these values, which keeps a second
   send path.
2. **The admin request no longer waits for the SCIM call.** An admin who
   saves a user sees success before the server has the change. The
   status and the failed list show what happened. Is this acceptable?
3. **Compaction during an outage.** Is "one row for each changed
   resource" a small enough bound, or must there be a cap that drops the
   rows and asks for a full sync?
4. **16 shards, fixed.** This allows up to 16 nodes to share the work. A
   setting could change it later, but a change moves keys between
   shards while rows wait.
