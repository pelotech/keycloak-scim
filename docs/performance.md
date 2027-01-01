# Performance and scale

This is a working notes document for performance characterization and
optimization. It is updated as new measurements land. The test
scaffolding is in `src/perfTest/`. Reports land in
`build/reports/perf/`.

## Measurement environment

Measurements run on local Docker Desktop, on a developer machine.
Each run boots Keycloak, osixia/openldap 1.5.0, and an embedded
WireMock SCIM server with 0 ms simulated latency. The numbers below were
measured on Keycloak 25.0.6. The harness now boots 26.0.8, the minimum
supported version, so a new run can differ. Numbers below are from
`1000`-user runs, unless noted. Throughput scales linearly to
10k.

Run with `./gradlew performanceTest -Dperf.userCount=N`.

## Findings to date

### Plugin overhead vs Keycloak alone

Same federation sync, same dataset, same backing LDAP, measured with
and without the plugin attached:

| Configuration | Time (1000 users) | Throughput |
| --- | ---: | ---: |
| Keycloak alone (no plugin) | 568 ms | 1760 users/sec |
| With plugin (event listener + scim-ldap-sync mapper) | 46 s | 22 users/sec |

The plugin adds about 80 times overhead. At 10k users, this is about
6 seconds versus about 7.6 minutes. **The plugin, not Keycloak's
federation layer, is the limiter.**

### What's NOT the bottleneck

These cheap operations were removed one at a time. Removing them made
no measurable difference:

- ScimClient construction per call. The plugin caches one client per
  (dispatcher, component). The pre-cache and post-cache numbers are
  within measurement noise, about 22 users per second either way.
  Apache HttpClient setup is not the main cost.
- The per-user `LOGGER.infof` call.
- The per-user `setSingleAttribute(LAST_SEEN_ATTRIBUTE, ...)` call.

The cache change is still correct architecturally: it bounds the
HTTP-client count and the resilience4j Retry registry size. The
plugin keeps it, but it does not move the throughput needle at this
scale.

### What IS the bottleneck

Per-phase timing inside `ScimClient.create`, for a 1000-user
`triggerFullSync`, instrumented with `ScimClientMetrics`. Release 2.0
removed that class. The perf harness now reads the SCIM series on
Keycloak's `/metrics` before and after each scenario, and prints the
change. See [Metrics](configuration.md#metrics).

```
ScimClient create: count=1002 total=43941ms (avg 43.85ms)
  applyModel:     0.52ms avg  (1.2%)
  query findById: 0.07ms avg  (0.2%)
  http send:     43.04ms avg (98.1%)
  applyResponse:  0.15ms avg  (0.3%)
  saveMapping:    0.08ms avg  (0.2%)
```

**98% of per-user cost is the SCIM HTTP send.** JPA and adapter cost
combined is under 1 ms. So optimizing JPA, serialization, or model
traversal would be rounding-error work. Only the HTTP path matters.

That 43 ms per localhost request is itself surprisingly high. For
now, treat it as the floor, and parallelize around it. A follow-up
may look into Apache HttpClient connection pool and keepalive tuning
inside the SCIM SDK.

### Async dispatch: ~9× throughput

Moving SCIM HTTP off the user-import thread, onto a worker pool
(default 8 threads), removes the serial wait on HTTP latency:

| Configuration | triggerFullSync (1000 users) | Throughput |
| --- | ---: | ---: |
| Keycloak alone, no plugin | 549 ms | 1821 users/sec |
| With plugin, sync dispatch | 46 s | 22 users/sec |
| With plugin, **async dispatch** | **5.4 s** | **186 users/sec** |

Lazy import is similar (4.5 s → 222 users/sec).

Verified at full 10k scale (`./gradlew performanceTest -Dperf.userCount=10000`):

| Scenario | Time (10k users) | Throughput |
| --- | ---: | ---: |
| Keycloak alone, no plugin | 2.84 s | 3520 users/sec |
| triggerFullSync with plugin | 46.18 s | 216.6 users/sec |
| Lazy-import via admin REST search | 1m 21.78s | 122.3 users/sec |
| Reconciler deletion (parallel) | 15.70 s | 636.9 deletes/sec |

Throughput holds, and slightly improves, at scale. JIT compilation
has more time to take effect, the worker pool reaches steady state,
and HTTP keepalive spreads out per-request setup cost. Lazy import is
slower than `triggerFullSync`, because each `users().search()` is a
separate admin REST round-trip, run one at a time on the test side.

The remaining gap to no-plugin throughput (about 245 versus about
3636 per second) comes from the 8-worker concurrency cap on a roughly
43 ms/request HTTP path: 8 / 0.043 is about 186, close to what we
observe. To push further, raise the pool size (the
`dispatch-threads` node option), or lower the per-request
HTTP cost.

Correctness note: workers run in their own Keycloak sessions, opened
through `runJobInTransaction`. So they re-fetch model objects by ID,
instead of capturing references from the caller's session. Submission
waits until the caller's transaction commits, through
`enlistAfterCompletion`. Without this, workers would open sessions
before the caller's writes commit, and `getUserById` would return
null. On a caller rollback, no SCIM operation fires. This matches
fail-open behavior.

### HTTP keepalive override: per-request cost down ~25%

The 43 ms/localhost-request floor turned out to come from a
hardcoded line in the SCIM SDK's HTTP layer:

```java
// Captain Goldfish scim-sdk-client 1.25.1, ScimHttpClient.getHttpClient()
clientBuilder.setConnectionReuseStrategy((response, context) -> false);
```

That forces a new TCP connection per request: a full handshake and
teardown on every call, paying the 30+ ms TCP cost each time.

The SDK calls a registered `ConfigManipulator`'s
`modifyHttpClientConfig` *after* that line, so the plugin can flip it
back. This was implemented in `KeepAliveConfigManipulator`:

- Restore `DefaultConnectionReuseStrategy.INSTANCE`. This honors
  server Keep-Alive headers, with default-keepalive HTTP/1.1.
- Apply `DefaultConnectionKeepAliveStrategy.INSTANCE`, Apache's
  reasonable default.
- Raise the connection pool: `maxPerRoute=32`, `maxTotal=64`. Apache
  HttpClient defaults to 2 per route and 20 total, well below the 8
  worker threads talking to one SCIM endpoint.

**Per-request HTTP cost (10k-user run, ScimClientMetrics):**

| Path | Before | After | Δ |
| --- | ---: | ---: | ---: |
| triggerFullSync | 43.04 ms | 33.97 ms | −21% |
| lazyImport | 38.56 ms | 24.15 ms | −37% |
| reconcilerDeletion | (not measured) | 25.23 ms | n/a |

Wall-clock time at 10k users is **within run-to-run noise** of the
pre-keepalive numbers, though. At 8 workers times 34 ms per request,
the run saturates at about 235 req/sec: the worker-pool ceiling, not
the HTTP ceiling. To use the per-request reduction, raise
the `dispatch-threads` node option (default 8).

Lazy import sees a bigger per-request improvement (−37%), because its
concurrent request count is lower. Each `users().search()` is a
separate admin REST round-trip, which gives keepalive more time to
pay off between calls.

Later, the plugin stopped using the SDK's HTTP client. SCIM requests now
use Keycloak's HTTP client, which keeps connections alive. Keycloak's
`spi-connections-http-client-default-*` options set its pool.
`KeepAliveConfigManipulator` is gone.

### Where the residual ~30 ms comes from: it's the test rig

After the keepalive override, per-request HTTP cost reported by
`ScimClientMetrics` was still about 25 to 34 ms, even on "localhost."
That number turned out to be a property of the test rig, not the
plugin or the SCIM SDK.

`HttpLayerBenchmark` (in `src/perfTest/`) removes the test rig, and
times the HTTP stack end to end against an in-process WireMock on a
loopback port. It tests three paths, 1000 sequential POSTs each:

| Path | Avg per-request |
| --- | ---: |
| JDK `java.net.http.HttpClient` (no SDK, no Apache) | 0.47 ms |
| Apache HttpClient + our keepalive config | 0.22 ms |
| SCIM SDK `ScimRequestBuilder.create(User).sendRequest()` | 0.17 ms |

All three are within measurement noise of each other. The SDK adds
nothing meaningful over raw Apache HttpClient. The HTTP stack on this
hardware sustains over 5000 req/sec per connection.

**The 30 ms in the perf test is the Testcontainers SSH tunnel.** The
integration and perf rig configures Keycloak, which is containerized,
to reach WireMock, which runs in-process on the host, through
`host.testcontainers.internal:<port>`. Testcontainers implements that
hostname by starting an SSHD container, and routing every
container-to-host packet through it:

```
keycloak-container → docker bridge → ssh-tunnel container →
docker bridge → host loopback → WireMock
```

Each round trip pays the bridge hop in both directions, plus the SSH
relay's per-packet handling. On this hardware that adds about 25 to
30 ms, even though the underlying TCP loopback takes about
200 microseconds.

Run it yourself:

```sh
./gradlew performanceTest --tests sh.libre.scim.perf.HttpLayerBenchmark
```

The third path now times the plugin's own send path, `ScimWire` on
`KeycloakWireTransport`, in place of the SDK. One run on the same machine
after that change: JDK 0.46 ms, Apache 0.23 ms, the plugin's path
0.33 ms. The plugin's layer still costs a fraction of a millisecond.

#### What this means for production

- The plugin's HTTP layer is **not** the per-request bottleneck. In
  production, per-request cost is whatever the network path to the
  SCIM server actually costs, usually the dominant term, plus a
  sub-millisecond layer cost from the plugin.
- The "8 workers times 34 ms, about 235 req/sec ceiling" extrapolated
  from the test rig was inflated by tunnel latency. In a deployment
  where the SCIM server is reachable on a real network at, say,
  10 ms round-trip time, 8 workers give about an 800 req/sec
  ceiling. On a fast LAN with 1 to 2 ms round-trip time, the worker
  pool is far more than realistic propagation volumes need.
- Raise the `dispatch-threads` node option when targeting a high-latency SCIM
  server, since the per-worker rate is `1 / RTT`. This is not to
  compensate for overhead the plugin adds.

#### Why we didn't fix the test rig (yet)

The fix is to put WireMock in a sibling Docker container on
Keycloak's network, instead of on the host, which needs no SSH
tunnel. This is a worthwhile follow-up, but it changes only the
perf-test numbers, not production behavior. So the existing rig
stays, and this gap is documented instead. This is tracked as a
follow-up, and is not a 1.0.0 blocker.

### Reconciler deletion: ~100× throughput

Same async-pool pattern applied to the deletion path. The reconciler
now runs in two phases:

1. **Identify candidates.** This runs sequentially, in the caller's
   session: one JPA query for the mapping list, then one
   `getUserById` call and one witness check per mapping. For 10k
   mappings, this is about 10 seconds of JPA-dominated work.
2. **Send DELETEs.** This runs in parallel, on the shared worker
   pool. Each delete runs in its own worker session, through
   `runJobInTransaction`. `CompletableFuture.allOf(...).join()` makes
   the endpoint wait for "all deletes complete" before returning, so
   the `{"deleted": N}` response is accurate.

| Configuration | 1000 deletes | 10k deletes | Throughput (10k) |
| --- | ---: | ---: | ---: |
| Synchronous (before) | 46.25 s | (extrapolated ~7.5 min) | ~22/sec |
| **Parallel (after)** | **0.46 s** | **15.70 s** | **636.9/sec** |

The deletion path is now actually faster than the import path, 15.7 s
versus 46.2 s for the same 10k users. DELETEs have no body to
serialize, no SCIM response to parse beyond the status line, and
pool-saturation effects, such as HTTP keepalive and JIT warmup, appear
earlier.

For 10k mappings, in the typical realistic case of hundreds of
deletions rather than 10,000, wall-clock time is dominated by the
Phase 1 mapping walk, about 10 seconds for 10k entries, not by the
deletes themselves. Parallelizing Phase 1 is a follow-up if an
operator's needs call for it. The current behavior is fine for the
deletion volumes most deployments see.

## Remaining headroom and follow-ups

1. **Perf-test rig fidelity**. The Testcontainers SSH tunnel adds
   about 25 to 30 ms per request, which dominates the
   per-request numbers in the perf reports. Putting WireMock
   in a sibling container on Keycloak's Docker network would remove
   the tunnel, and give realistic per-request numbers. This affects
   only test-rig measurements, not production behavior.
2. **SCIM `/Bulk` batching**, where the remote supports it. This
   collapses N requests into one. It reduces per-request fixed cost,
   but only where the remote implements `/Bulk`; many do not.
3. **Group membership at scale**. `GroupAdapter.apply(GroupModel)`
   loads all members on every group event, and a 10k-member group's
   PUT carries 10k Member objects, each needing a JPA `findById`.
   Even a single membership change re-sends the full membership list.
   Incremental PATCH (`op=ADD` or `op=REMOVE` on `members`), instead
   of a full replace, is the right shape. This exists as a config
   setting (`groups-update-method`), but the client-side code still rebuilds
   the full member list instead of patching only the change.
4. **LDAP-group-membership-from-LDAP gap.** The scim-ldap-sync mapper
   has no `onImportGroupFromLDAP` hook. Groups federated from LDAP do
   not propagate. This is an architectural gap, to address
   separately.

## Why async dispatch is the eventual answer

Even after every plugin-side micro-optimization, the user-import path
stays synchronous with respect to the SCIM POST. In production, with
realistic SCIM server latency of 50 to 200 ms per request, this caps
throughput at `1000 / latency_ms` users per second, purely
network-bound. At 100 ms latency, that is 10 users per second.

To exceed that, we need parallelism or batching:

- **Async dispatch.** Queue SCIM operations on a background worker
  pool, and return right away from the import path. SCIM latency no
  longer slows the federation sync.
- **Batching with SCIM `/Bulk`.** Collect N operations, and submit
  them as one HTTP request. This is useful only where the remote SCIM
  server implements `/Bulk`; many do not.

Async is the lever that applies more universally. The trade-off is in
failure handling. Today the plugin is fail-open, and discards the
operation on error. With a queue, the goal is at-least-once delivery
and back-pressure handling. Some design ideas from the LDAP-deletion
reconciler, such as idempotency and threshold-based correctness, carry
over.

## Memory & worst-case under load (dispatch queue)

> 3.0 replaced the dispatch queue, the bulk lane, and the group lane with
> the transactional outbox. The numbers in this section and the next
> ones are from 2.x. They show why the queues were bounded. See
> [The outbox](configuration.md#the-outbox). For the 3.0 numbers, see
> [The outbox under a large LDAP sync](#the-outbox-under-a-large-ldap-sync-30).

Throughput is not the only axis. Predictable memory and a bounded
worst case matter at least as much. The async dispatch worker pool is
`Executors.newFixedThreadPool(8)`, backed by an **unbounded
`LinkedBlockingQueue`**. Keycloak imports federation users one per
transaction, and enlists a SCIM operation at each commit. This races
far ahead of the 8 SCIM workers, so the queue absorbs the whole sync
with **no back-pressure**. Measured by `DispatchMemoryWorstCaseIT`, a 2.x
test that 3.0 replaced with `OutboxLargeSyncPerfTest`
(Keycloak container memory sampled through cgroup):

| Scenario | Peak KC mem | Notes |
| --- | ---: | --- |
| fast sink, 1k users | 742 MiB | |
| fast sink, 10k users | 1143 MiB | climbs 619→1143 as backlog builds |
| **no plugin**, 10k users | 1038 MiB | Keycloak-only baseline |
| slow sink (200ms), 10k users | 1219 MiB | elevated for the full 264s drain |

**The decisive finding (slow 200 ms server, 10k users):** the sync
trigger **returned in 4.9 s with only 176 of 10,000 SCIM POSTs done,
and 9,824 operations still queued.** Keycloak finished importing all
10k users while about 98% of the SCIM work sat in the unbounded
queue. That backlog then drained over 264 s, at about 38 per second
(the 8-worker, 200 ms ceiling). The import is **not** throttled by
the downstream server. There is **zero back-pressure**.

Implications:
- **Memory is not bounded.** The queue holds the full sync's backlog.
  The plugin's memory delta over Keycloak-alone is about 105 MiB
  (fast) to about 181 MiB (slow) at 10k users, and it **scales with
  N**: at 100k users the queue would hold about 98k task closures. A
  slow or unavailable SCIM provider turns a sync into a heap spike
  sized to the user count.
- **`/Bulk` does not fix this.** It reduces request *count*, not
  queue depth, and it *adds* a buffer. The high-value fix for
  predictable memory and worst-case behavior is to **bound the
  dispatch queue and apply back-pressure**: block the import producer
  when the queue is full. This way, a slow SCIM server slows the sync
  instead of growing the heap without limit.

## SCIM /Bulk: latency-swept characterization

Once the dispatch queue is bounded and back-pressured (above), the
open question for `/Bulk` is no longer memory. It is **wall-time
payoff**: does coalescing K user-creates into one `POST /Bulk`
actually speed up a sync, and where? `BulkLatencySweepIT` sweeps
**bulk {on, off} times sink latency {fast 5 ms, medium 50 ms, slow
200 ms}**, at a fixed `N = -Dperf.userCount` (default 2000). It times
the full sync plus async drain, and counts the HTTP requests the SCIM
server saw.

Measured with N = 2000, batch size K = 20, and 8 workers. **Each cell
ran 5 times**, with a fresh realm per repeat. The realm was deleted
between repeats, so Keycloak's own footprint did not drift into the
next run. Memory is reported as a **baseline-corrected delta**: the
container RSS peak during the sync, minus a quiescent sample taken
just before it. This isolates the sync's cost from Keycloak's roughly
1 GB absolute baseline:

| Lane | Sink | HTTP req | Ratio (N/req) | Wall (s) mean [min–max] | Mem Δ MiB mean [min–max] |
| --- | ---: | ---: | ---: | ---: | ---: |
| bulk-on | 5 ms | ~238† | ~9.2† | 6.1 [5.6–7.1] | 59 [22–121] |
| bulk-on | 50 ms | 108 | 18.5 | 5.8 [5.8–5.8] | 3 [2–6] |
| bulk-on | 200 ms | 108 | 18.5 | 7.5 [7.5–7.5] | 9 [0–12] |
| bulk-off | 5 ms | 2002 | 1.00 | 2.6 [2.5–2.6] | 2 [0–6] |
| bulk-off | 50 ms | 2002 | 1.00 | 14.1 [14.0–14.4] | 17 [7–23] |
| bulk-off | 200 ms | 2002 | 1.00 | 53.4 [52.4–53.8] | 10 [2–19] |

† Bulk-on at 5 ms is the one non-deterministic throughput cell. The
request count varied from 160 to 360 across the 5 repeats (ratio 5.6
to 12.5), because at a fast SCIM server the queue drains as fast as
it fills. So each `drainTo` grabs an erratic handful, well under K.
All other cells are steady, with wall-time standard deviation of
0.6 s or less.

The **request ratio** column matters most here. It proves batching
engaged, and it separates "fewer requests" from "shorter wall-time."
Bulk-off stays flat at 1.00, one `POST /Users` per user. Bulk-on
rises from 4.2 toward K (about 18) as the SCIM server gets slower.
The bulk lane coalesces by draining whatever is already queued: it
takes one item, then drains up to K−1 more. There is no flush timer.
At 5 ms, the SCIM server drains about as fast as the import enqueues
work, so a worker's drain usually finds the queue nearly empty, and
batches only a few operations, well under K=20. This makes
amortization weak. At 50 ms or slower, operations build up in the
queue between drains, so each drain grabs about K, and each
`POST /Bulk` covers about K operations. Batch fill is latency-driven:
the amortization effect kicks in exactly on the slow SCIM servers
where it matters.

### Memory: no real bulk-vs-per-op difference (the apparent gap was baseline drift)

A first single-sample pass reported *absolute* peak RSS of 733 to
894 MiB, and looked like bulk used about 100 MiB less at 50 and
200 ms. That was a measurement artifact. Over a run, Keycloak's own
footprint drifts a lot. The quiescent baseline climbed from about
644 MiB to about 1200 MiB across the 30 syncs, as the JVM warmed up
and caches filled, regardless of which lane was active. A single
absolute-peak sample was mostly reading that drift, not the sync
itself.

Baseline-corrected over 5 repeats, the sync's actual memory cost is
**small for both lanes**: single-digit to low-double-digit MiB on top
of Keycloak's roughly 1 GB baseline. The lanes are comparable; it is
not a case of "bulk crushes per-op":

- **50 ms:** per-op 17 [7–23] versus bulk 3 [2–6] MiB. The ranges do
  not overlap, so bulk has a real but tiny edge, about 14 MiB, about
  1% of footprint.
- **200 ms:** bulk 9 [0–12] versus per-op 10 [2–19] MiB. These ranges
  overlap, so they are indistinguishable.
- **5 ms:** bulk 59 [22–121] versus per-op 2 [0–6] MiB. Here bulk is
  clearly *higher* and noisy. This is the transient churn of erratic
  batch assembly at a fast SCIM server.

Net result: **memory is not a `/Bulk` differentiator.** Bulk neither
wins nor loses clearly on memory. The per-sync deltas are small,
mixed in sign, and small next to Keycloak's own footprint and its
run-to-run drift. The throughput numbers, wall-time and request
ratio, tell the real and only reliable story.

### Honesty caveat: what this measures (and does not)

WireMock applies only a per-**REQUEST** fixed delay, the round-trip
component, and models **NO** per-operation server processing cost. So
this test measures bulk's **round-trip amortization only**: saving
(K−1) round trips per batch of K. It is a **lower bound** on
real-world benefit. A real SCIM server also amortizes per-request
parse, auth, dispatch, and framework overhead, which WireMock cannot
represent. Read the table as "**at least** this much" payoff, **not**
"exactly this much." It makes **no** claim about server-side
amortization.

### K-sensitivity (analytic)

The batch size K was a JVM property (`-Dscim.dispatch.bulkBatchSize`)
of the Keycloak **container** when we measured, and the shared perf
container starts once. So K could not vary per cell on it. K is now the
component setting `users-bulk-batch-size`, so a later run can vary it
for each component. The effect of K is therefore reported
**analytically**: bulk request count scales as **⌈N/K⌉**. The
measured request ratio at K=20 (about 18, once batches fill) shows
the mechanism at work: halving K doubles requests, and doubling K
halves them, all else equal. A later run can set `users-bulk-batch-size` on each component to
measure other K values directly.

### Takeaway: where /Bulk pays off

`/Bulk` pays off **most on high-RTT or slow SCIM servers, and least
(it actually loses) on fast or local ones.** At 200 ms, bulk drains
2000 users in **7.5 s versus 53.4 s** for per-op, a **roughly 7×
wall-time win**. At 50 ms, it is **5.8 s versus 14.1 s** (about
2.4×). But at 5 ms, bulk is **slower** (6.1 s versus 2.6 s). When a
round trip is cheap, the batching lane's coalescing and
small-partial-batch overhead cost more than the round trips they
save. A fast SCIM server keeps the queue near empty, so `drainTo`
rarely fills a batch, and the per-op lane's raw 8-worker concurrency
wins instead. The crossover sits at a low single-digit-millisecond
round-trip time, so network distance to the SCIM server governs the
payoff almost entirely. **Decision input for further `/Bulk`
investment (replace, delete, membership):** prioritize it for
deployments whose SCIM target is remote or high-latency. For local or
very-low-latency servers, the per-op lane is already faster, so
`/Bulk` should stay opt-in; it remains off by default. Because
WireMock models round trips only, these wins are a floor. A real
server's per-request overhead would push the crossover lower, and
widen the slow-server advantage.

## Role refresh

A role refresh reads every mapped user of a component. It sends only the
users whose SCIM body hash changed. These numbers are for a refresh with no
change. The test is `RoleRefreshPerfTest`. The rows came from:

```
./gradlew performanceTest --tests '*RoleRefreshPerfTest' -Dperf.userCount=<users>
```

Setup: Keycloak 25.0.6, Apple M4 Max with 36 GiB of memory, Docker through
OrbStack, embedded WireMock SCIM server with 0 ms latency. One run per row.
The realm holds the seeded users plus two users from the LDAP seed file, so
it maps 2 more users than the count in the first column.

| Users | Role refresh, no change | PUT requests during the refresh | Manual sync with this feature |
| ---: | ---: | ---: | ---: |
| 1,000 | 1,203 ms | 0 | 3,164 ms |
| 5,000 | 4,411 ms | 0 | 10,098 ms |

The test counts the PUT requests in WireMock before and after the refresh.
The count did not change. The test also checks that the manual sync sent
one PUT for each mapped user and reported no failure. So every mapped user had a
hash before the refresh ran.

The manual sync sends every user once. With this feature it also writes one
body hash for each user, in its own short transaction. To see what this
feature adds to a manual sync, the same steps ran without the role refresh
on the code before this feature (the 1.8.0 release plus the changes made
since). That baseline used a temporary copy of this test.
It compares the whole feature, not only the hash write.

| Users | Manual sync, before this feature | Manual sync, with this feature |
| ---: | ---: | ---: |
| 1,000 | 2,790 ms | 3,164 ms (3,745 ms in an earlier run) |
| 5,000 | 11,235 ms | 10,098 ms (10,512 ms in an earlier run) |

One run each cannot separate the cost of this feature on a manual sync from
the run-to-run noise of this rig. The two runs with the feature differ from
each other by up to 0.6 s. At 5,000 users the runs with the feature were
faster than the baseline. At 1,000 users they were slower.

### 10,000 users

A 10,000-user run first failed. The manual sync stopped after about 6,300
replaces with `NoHttpResponseException: host.testcontainers.internal failed
to respond`. The code before this feature stopped at the same point.

The cause was in the SCIM client. The plugin asked for gzip responses. In the
Keycloak JVM, the SCIM SDK closed each compressed response before the end of
the HTTP body, so the client discarded the connection after every request. A
sync therefore opened one TCP connection for each user. On this rig, each of
those connections also uses a local port on the macOS host, for the
Testcontainers tunnel to WireMock. macOS has 16,384 such ports, and a closed
connection keeps its port for 30 seconds. The import and the sync together
opened about 16,300 connections in that time, and new connections failed.

The client now asks for uncompressed responses, so a sync page reuses one
connection. `ScimConnectionReuseIT` checks this in a Keycloak container.

Measured after that fix, on Keycloak 26.0.8, on the same machine, one run:

| Users | Role refresh, no change | PUT requests during the refresh | Manual sync |
| ---: | ---: | ---: | ---: |
| 10,000 | 17,657 ms | 0 | 18,263 ms |

This row has a different Keycloak version and the connection fix, so do not
compare it directly with the rows above. The event and import path still
opens one connection for each user, because each task has its own client.

### Disabled mapped users in the page query

The user refresh pages now also read disabled users that have a mapping
(see [Periodic sync and role refresh](configuration.md#periodic-sync-and-role-refresh)).
The query gained an `exists` clause on `SCIM_RESOURCE`. A changed users
sync with no change does the same work as a role refresh, so the role
refresh measures it.

Same command as above, Keycloak 26.0.8, the same machine, one run of each
row. "Before" is `main` without the clause.

| Users | Role refresh, before | Role refresh, after | Manual sync, before | Manual sync, after |
| ---: | ---: | ---: | ---: | ---: |
| 1,000 | 1,553 ms | 1,732 ms | 3,874 ms | 4,449 ms |
| 5,000 | 6,336 ms | 6,538 ms | 11,534 ms | 11,815 ms |

All refreshes sent 0 PUT requests. The difference is 0.2 to 0.6 s in each
row, and it does not grow with the user count. That matches the run-to-run
noise of this rig (up to 0.6 s, above), not a cost per user.

## Large group migration (2.0)

This scenario rehearses one operator task. The operator moves a role from
direct user grants to a grant through one group. To do this, an operator
script adds about 4,500 existing users to that one group through the admin
API. It sends one `PUT /admin/realms/{realm}/users/{id}/groups/{groupId}`
per user, 8 requests in parallel. The test is
`LargeGroupMigrationPerfTest`:

```
./gradlew performanceTest --tests '*LargeGroupMigrationPerfTest' \
  -Dkeycloak.image=quay.io/keycloak/keycloak:26.8.3 -Dperf.migration.users=4500
```

Other settings: `-Dperf.migration.concurrency` (default 8),
`-Dperf.migration.patchDelayMs` (default 50),
`-Dperf.migration.coalesceSeconds` (default 2), and
`-Dperf.migration.runs=off,coalesce,role` (default all three).

Setup: Keycloak 26.8.3 on Postgres 16, one node, Apple M4 Max with 36 GiB
of memory, Docker through OrbStack, embedded WireMock SCIM server. One realm
per run, one SCIM component with `groups-enabled=true`, the default
`groups-update-method=patch`, `sync-export=true`, and the `scim` event
listener. The test creates the users through the admin API, waits until each
user has a SCIM mapping, creates the group, and runs one changed users sync,
so that each user has a body hash, as on a live system. The setup has no
server delay. From the start of the migration, the server waits 50 ms
before it answers each group PATCH, group PUT, and user PUT.

The server keeps a model of the group's members. It applies each group
PATCH and PUT in arrival order. After each run, the test waits until the
plugin is idle and compares the model with Keycloak's member list. Then it
runs one changed users sync and compares again.

The runs:

- **off**: `groups-coalesce-seconds=0`, the default. Each join sends one
  PATCH inside the admin request.
- **coalesce 2 s**: `groups-coalesce-seconds=2`. The group lane collects the
  joins and sends them after the commit.
- **role**: as **off**, but each user already has a role with the `scim`
  attribute, and the group gives the same role. So each join also sends a
  user PUT. This is the real shape of the migration.
- **coalesce 10 s**: `groups-coalesce-seconds=10`, with 1,500 users, to show
  how the wait time changes the result.

| Run | Users | Admin wall time | Last group write | Admin p50 / p95 / p99 / max | Group PATCH | Members per PATCH (max / mean) | User PUT | Changed sync after |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| off | 4,500 | 36.7 s | 36.7 s | 63 / 72 / - / 344 ms | 4,500 | 1 / 1 | 0 | 5.8 s: 1 PATCH, 0 user PUT |
| coalesce 2 s | 4,500 | 37.7 s | 39.6 s | 15 / 48 / 1,688 / 1,788 ms | 53 | 100 / 84.9 | 0 | 5.5 s: 1 PATCH, 0 user PUT |
| role | 4,500 | 69.2 s | 69.2 s | 121 / 130 / 139 / 490 ms | 4,500 | 1 / 1 | 4,500 | 273 s: 1 PATCH, 4,500 user PUT |
| coalesce 10 s | 1,500 | 51.3 s | 61.2 s | 17 / 49 / 9,614 / 9,662 ms | 18 | 100 / 83.3 | 0 | 2.7 s: 1 PATCH, 0 user PUT |

The first run of **off** did not record p99. A second run of **coalesce
2 s** gave the same result as the first (37.5 s, 53 PATCH requests, max
1,698 ms).

In all runs:

- The server's member set was equal to Keycloak's member set, after the
  migration and after the changed sync. No member was missing or extra.
- No admin request failed. The server answered no request with an error.
- The Keycloak log had no WARN or ERROR line during the migration and the
  sync. There was no back-pressure WARN.
- The used heap after the run was 122 to 170 MiB. The highest sample during
  a run was 200 MiB.

### What the numbers show

**Coalescing does not make this migration faster.** With
`groups-coalesce-seconds=2`, the server gets 53 requests instead of 4,500,
but the migration takes the same time. Most admin requests end in 15 ms,
and about 1 in 20 waits up to 1.8 s. With 10 seconds, the slow requests
wait up to 9.7 s, and the migration takes 51 s for 1,500 users.

The cause is the group lane. One group always goes to one worker, and each
worker has a queue of `dispatch-queue-capacity` changes (default 256). The
worker takes the first change, waits the full `groups-coalesce-seconds`,
and then takes the queued changes. When the queue is full during the wait,
the admin request blocks after its commit until the wait ends. So one group
gets at most about `dispatch-queue-capacity / groups-coalesce-seconds`
changes per second: about 128 at 2 s, 26 at 10 s, and 4 at 60 s. At 60 s,
this migration would take about 18 minutes, and each blocked request would
wait up to 60 s. Such a wait is longer than `dispatch-block-warn-seconds`,
so it also logs back-pressure WARNs.

**A role on the group doubles the admin time and fills the next changed
sync.** Each join sends a user PUT and a group PATCH inside the request.
Each user PUT also clears the user's body hash. So the next changed users
sync sends every migrated user again: 4,500 PUT requests, one at a time,
273 s at 50 ms per request. The next role refresh does the same if it runs
first.

**The changed sync sent the whole group in one PATCH.** After the
migration, the sync sent one PATCH that replaced the 4,500 members.
Since 2.1, the sync uses `groups-patch-batch-size`: one PATCH replaces
the members with the first 100, and 44 more PATCH requests add the rest.

### What an operator should set for this migration

- Keep `groups-coalesce-seconds=0` (the default) for a bulk change to one
  large group. The admin requests take one SCIM round trip longer, but the
  time is even and easy to predict. With 8 parallel requests and a 50 ms
  server, the migration runs at about 120 joins per second.
- If you use coalescing for normal traffic, keep the value small (1 to 2
  seconds), or raise `dispatch-queue-capacity` above the number of changes
  to one group in one wait. Do not expect a bulk script to finish sooner.
- Plan for the changed users sync after a migration through a group that
  gives a SCIM role. It sends every migrated user once. Run it in a quiet
  period, or turn on `users-bulk-replace` if your server supports `/Bulk`.
- Make sure that your SCIM server accepts one PATCH with all members of the
  group. If it limits the operations or the body size, set
  `sync-export-changed-groups=false`.

## The outbox under a large LDAP sync (3.0)

This scenario comes from the outbox design (see
[the design](design/2026-12-31-transactional-outbox-design.md), section
Tests). A full LDAP sync imports 10,000 users while the SCIM server
fails. Then the server comes back. The test is `OutboxLargeSyncPerfTest`:

```
./gradlew performanceTest --tests '*OutboxLargeSyncPerfTest' \
  -Dkeycloak.image=quay.io/keycloak/keycloak:26.8.4 -Dperf.userCount=10000
```

Setup: Keycloak 26.8.4 on Postgres 16, one node, default heap and
`dispatch-threads=8`. Apple M4 Max with 36 GiB of memory, Docker through
OrbStack (14 CPUs and 16 GiB for the Docker VM), osixia/openldap 1.5.0,
and an embedded WireMock SCIM server with no delay. Other test runs
shared the machine, so take the times as rough values. Each sync uses a
new realm, so each one imports all 10,002 LDAP users (10,000 seeded and
2 from the test data). The SCIM component has the default settings:
groups off, `users-bulk-create` off. So each user makes one outbox row.

The runs, in this order:

1. **none (first)**: LDAP only, no SCIM component.
2. **up**: SCIM and LDAP. The server answers.
3. **down**: SCIM and LDAP. The server answers `503` to each request
   during the sync. After the sync, the server answers again.
4. **none (last)**: LDAP only, again.

| Run | Sync time | Outbox rows after the sync | Time until the outbox is empty |
| --- | ---: | ---: | ---: |
| none (first) | 43.7 s | - | - |
| up | 36.9 s | 0 | 0.6 s after the sync |
| down | 27.6 s | 10,002 | 10.9 s after the server came back |
| none (last) | 24.7 s | - | - |

The down run, in detail:

| Measure | Value |
| --- | --- |
| Outbox inserts per second during the sync | 361 mean, 434 in the busiest second |
| Outage (503 from the start of the sync until the server came back) | 28.2 s |
| SCIM requests during the outage | 359 (about 120 sends, 3 tries each) |
| Highest `ATTEMPTS` of a row when the server came back | 2 |
| Longest backoff left when the server came back | 1.8 s |
| Drain after the server came back | 10.9 s, 917 rows per second, 0 failed rows |
| Table size after the sync (`pg_total_relation_size`) | 5.4 MiB: table 2.1 MiB, indexes 3.3 MiB, 10,002 live rows |
| Table size after the drain, before vacuum | 5.4 MiB, 0 live rows, 10,199 dead rows |
| Table size after `VACUUM` | 3.4 MiB: table 0 bytes, indexes 3.4 MiB |
| Used heap, highest sample during the sync and the drain | 323 MiB |
| Used heap after the drain | 235 MiB |
| Container memory, peak | 905 MiB |
| Outbox WARN lines in the log | 117 |
| Admin user update, empty outbox (n=40) | p50 9 ms, p95 16 ms, max 16 ms |
| Admin user update, 10,002 rows wait, server down (n=40) | p50 6 ms, p95 11 ms, max 13 ms |
| Admin user update, during the drain (n=41) | p50 8 ms, p95 16 ms, max 20 ms |

A 1,000-user run gave the same shape: 228 inserts per second, 840 kB after
the sync, 400 kB after `VACUUM`, a 3.2 s drain.

### What the numbers show

**The outbox adds little to the sync.** The sync with the server down
took 27.6 s. The LDAP-only sync after it took 24.7 s. So the outbox
costs about 3 s, or about 12%, for 10,000 users. The design estimated
5 to 10%. The first sync ran on a
cold JVM, and each sync adds 10,000 users to the database, so the order
of the runs moves the times by more than the outbox does. The inserts
follow the import: about 360 rows per second is the import rate of
Keycloak, not a limit of the outbox.

**The sync no longer depends on the server.** In 2.x, a slow server
slowed the sync, because the bounded queue blocked the import. Now the
sync writes rows and ends. With the server up, the sender kept up with
the import, and the outbox was empty 0.6 s after the sync ended.

**The table growth is small and bounded by the backlog.** 10,000 rows
take about 5.4 MiB, about 560 bytes per row with its indexes (the table
alone is about 220 bytes per row). A 100,000-user backlog needs about
55 MiB. The design estimated 300 bytes per row and 30 MB; the indexes
make the real value about two times larger, which is still small. After the drain, the rows are
dead, and the table keeps its size until vacuum. `VACUUM` gives the
table space back (0 bytes), but not the index space. The indexes keep
their peak size (3.4 MiB here) and reuse the pages for the next rows.
This is normal for Postgres B-tree indexes. `REINDEX` gives the space
back if a very large backlog left big indexes.

**The drain is fast after a short outage.** 10,002 rows went out in
10.9 s, 917 rows per second. No row failed. The outbox backoff kept the
sender quiet during the outage: 359 requests and 117 WARN lines in 28 s,
not one request for each row.

**Admin requests do not slow down.** An admin change is one more insert.
Its latency stayed at 6 to 9 ms (p50) with 10,000 rows in the table and
during the drain.

**The heap stays flat.** The rows are in the database, not in memory.
The highest used heap was 323 MiB during a 10,000-user sync and drain.

### Red flags

- **A longer outage turns rows `failed`.** This is not measured here;
  it follows from the code. A row becomes `failed` after 10 failed
  sends. The backoff between sends doubles from 1 s to 256 s, so the
  ten sends of one row take about 9 minutes. The sender reads the oldest
  due rows first, so the first rows reach `failed` about 9 minutes into
  an outage. Over hours, most of the backlog does. An operator must
  then use the retry route. A `503` or a refused connection counts the
  same as a `400`. See the roadmap.
- **The drain after a long outage waits for the backoff.** Here the
  longest backoff left was 1.8 s. After a long outage, a row can wait up
  to 5 minutes (the longest backoff) after the server is back.
- **The indexes do not shrink after the drain.** See above. Only a very
  large backlog makes this matter.
