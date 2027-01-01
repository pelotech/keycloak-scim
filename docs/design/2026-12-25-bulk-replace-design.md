# User replaces of a sync through SCIM /Bulk

**Status:** approved design
**Date:** 2026-12-25

## Problem

A full sync sends one `PUT /Users/{id}` for each mapped user. At 1,000
users, that is 1,000 round trips. Against a remote SCIM server, the round
trips cost most of the sync time. Today only the user creates from LDAP can
use `/Bulk` (`users-bulk-create`). The changed sync and the role refresh
send their changed users one at a time too.

## Decision

### The setting

Add a new boolean component setting, `users-bulk-replace`. Default off.
Label: "Users: replace in bulk on SCIM sync".

- `users-bulk-create` keeps its name and type. A rename, or a change from a
  boolean to a choice, would break the stored configuration of existing
  users.
- `users-bulk-batch-size` sets the size for both settings. A second size
  setting would add a choice that few operators need.
- No `admin-on-failure` check. A sync never undoes a change, and the
  replaces go out inside the sync, not after a commit.

### Where the replaces go

The sync thread sends them inline, in batches. They do **not** go through
`ScimBulkLane`.

- The lane is async and runs after the commit. The sync result counts and
  the `sync-on-failure` policy need the result of each send in the run.
- The lease check and the page budget run between rows. They stay correct
  only when the send happens in the page.
- A 404 re-create changes the mapping row. It must happen in the page
  transaction.

### How a page becomes /Bulk requests

`RefreshPageStep` turns on batching for the page client of a user refresh
(not for groups). `ScimClient.refreshOne` applies the user and does the
hash skip as before. Then, for a user it must replace, it keeps the applied
adapter, the mapping row and the body hash in a list, and returns
`DEFERRED`. When the list holds `users-bulk-batch-size` users, the same call
sends them in one `/Bulk` request and returns the result of the batch. At
the end of the page, the step sends the rest.

- Each operation has the method the single path uses: `PUT` with the full
  body, or `PATCH` when `users-update-method=patch`. Its `bulkId` is the
  Keycloak user id. A response operation matches by `bulkId`, else by a
  `location` that ends with the remote id.
- Creates do not change. They still go one at a time inline, or through the
  lane with `users-bulk-create`.

### Results of each operation

A failed operation does not drop the others.

- 2xx: count as updated. Store the body hash with the same compare-and-set
  as a single send, so an event that cleared the hash during the send wins.
  The expected old hash is the one read when the user went into the batch,
  as the single path reads it before its send.
- 404: send that user again on the single path. It does the PUT, gets the
  404 and re-creates the user, as today. This costs one extra request for a
  user that is rare.
- Other status: count as failed. The status goes through the same failure
  classes as a single send, so `sync-on-failure` decides on it. No hash is
  stored, so the next changed sync sends the user again.
- No response operation for a user: count as failed.

The batch returns `STOP` if any operation says stop, `THROTTLED` if all of
them were throttled, else `CONTINUE`.

### When the whole request fails

- A 4xx other than 429, or a 501: the server has no `/Bulk`, or the request
  is too large. Send each user of the batch on the single path. So a server
  without `/Bulk` still gets every replace. A warning names the status.
- A 2xx without a body that can be read: the same fallback.
- A 5xx, a 429, or a transport error after the retries: count each user as
  failed with that failure. The policy decides. A single send would fail
  the same way, so a fallback only costs time.
- After a 404, 405 or 501, the plugin remembers "no `/Bulk`" in the
  capability cache (below). The rest of the page and the next batches skip
  `/Bulk`. A 413 or another 4xx does not mark it: the next batch may fit.

### What the server says about /Bulk

Without this, a server with no `/Bulk` gets one failed `/Bulk` request and
one warning per batch, then the single sends. At 1,000 users and batch 20,
that is 50 extra requests and 50 warnings on every sync.

- The plugin reads `GET {base}/ServiceProviderConfig` once, before the first
  batch. It uses the client's auth headers, timeouts and bounded response
  read, with no retry.
- It keeps the result in a node-wide cache, keyed by the component id. Each
  entry holds the base URL, so a change of the endpoint reads the document
  again. An entry lives one hour. The map has at most 1,024 entries; when it
  is full, it is cleared. Each component has one entry, so the bound only
  matters when components come and go. This follows the OAuth discovery
  cache.
- `bulk.supported=false`: the page client does not batch. Each replace goes
  out on the single path. No `/Bulk` request is sent.
- `bulk.maxOperations > 0`: the batch size is
  min(`users-bulk-batch-size`, `maxOperations`). The bulk lane uses the same
  cap for creates.
- A failed read, or a document with no `bulk` part or no `supported` flag:
  try `/Bulk` and fall back, as before. The failure is cached too, so the
  plugin logs it once per hour, not once per batch.
- `bulk.maxPayloadSize` is not used. To honor it, the plugin would have to
  measure each request body and split the batch. A request over the limit
  gets a 413 and falls back.
- A /Bulk create that gets 404, 405 or 501 marks the cache too.

### Metrics

The timer `keycloak_scim_requests_seconds` has one sample for the whole
`/Bulk` request. A batch with 19 failed operations still shows
`outcome=success`. So a counter, `keycloak_scim_bulk_operations_total`,
counts each operation of a `/Bulk` response. Its tags are realm, component,
resource, operation (`bulk_replace` or `bulk_create`) and outcome
(`success`, `client_error`, `server_error`, or `missing` when the response
has no operation for the user). A user that falls back to the single path
is not counted here; the timer counts its request.

### Sync lease and page budget

- The step checks the lease and the budget after every row, as before. A
  deferred row is cheap, so the checks run often.
- At the end of the page, the step sends the rest of the list, unless the
  page stopped for a lost lease, a failed transaction, a policy stop, or a
  throttle streak. Those stops end the run, and the run counts as
  incomplete. The rows in the list are not sent and not counted.
- After a lost lease, the run sends at most one more batch. Today it sends
  at most one more PUT.
- The page budget can run over by one `/Bulk` request. It could already run
  over by one push.
- The throttle streak ignores a `DEFERRED` row. A throttled batch counts
  once. So the streak counts requests in a row, not users.

### Memory

The list holds at most `users-bulk-batch-size` applied adapters for one
page. The step sends it before the page commits. So the extra memory is one
batch of user bodies, whatever the sync size.

### Groups

Out of scope. `groups-update-method` and the group stage do not change.
A group send can carry many members, so a group in a `/Bulk` request needs
its own size limit.

## Tests

- Unit: batching (a full list sends one request, the rest goes at the end
  of the page), the result of each operation, the hash for the 2xx
  operations only, the fallback, the page-end rules. The capability
  cache (hit, TTL, key change, failed read, size bound), `supported=false`,
  the `maxOperations` cap, the "no `/Bulk`" mark after a fallback, and the
  counter of each operation.
- Integration: a full sync of N mapped users sends ceil(N / batch) `/Bulk`
  requests and no single PUT. One failed operation leaves its hash out, and
  the next changed sync sends only that user. A server that answers 404 on
  `/Bulk` still gets every replace. A server whose document says
  `bulk.supported=false` gets no `/Bulk` request.

## Measured

One full SCIM sync of 1,002 mapped users (1,000 seeded plus 2 in the LDAP
seed file), `users-bulk-batch-size` 20, against WireMock with a fixed
delay on each request. Three runs each, after a warm-up. Ad-hoc run on
Keycloak 26.8.3.

| Delay per request | One PUT per user | `/Bulk` | Result |
| ---: | ---: | ---: | --- |
| 0 ms | 2.8 to 5.3 s | 1.8 to 2.7 s | about the same, or a little faster |
| 20 ms | 27.4 to 30.4 s | 3.2 to 3.5 s | about 8 times faster |
