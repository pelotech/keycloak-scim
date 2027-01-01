# Keycloak API evaluation

Status: first pass, 2026-12-19. Evidence comes from the Keycloak 26.0.8
compile jars, the Keycloak 26.8.2 server jars, the SCIM SDK 1.25.1 jar,
and Keycloak source at tag 26.8.2.

## Goal

Find the places where the plugin builds its own infrastructure, or uses
an old Keycloak API, when Keycloak offers a supported one. For each
place, say whether we should change it, could change it, or should keep
it.

## Summary

| Area | Today | Keycloak API | Verdict |
| --- | --- | --- | --- |
| OAuth token requests | `HttpClients.createDefault()` | `HttpClientProvider` | Should change |
| Secrets in component config | Read as plain text | `session.vault()` | Should change (the help text claims vault support) |
| SCIM HTTP: proxy | None | Keycloak proxy mappings | Should change |
| SCIM HTTP: trace context | No `traceparent` header | OpenTelemetry propagators | Should change |
| SCIM HTTP: hostname check | Own system property | `TruststoreProvider.getPolicy()` | Could change |
| SCIM HTTP: client | SDK builds its own | `HttpClientProvider` | Could change, needs a design |
| Metrics | Counters, not exported | Micrometer global registry | Could change |
| Reconcile endpoint auth | Own bearer-token check | `AdminRealmResourceProvider` | Could change |
| Deprecated calls | 3 Keycloak APIs | 1 replacement works on 26.0.8 | Should change (small) |
| Tracing spans | `GlobalOpenTelemetry` | `TracingProvider` (26.1+) | Keep for now |
| Worker threads | Own executor with back pressure | `ExecutorsProvider` (unbounded queue) | Keep; add a drain on shutdown |
| Sync lease | Own JPA lease with heartbeat | `ClusterProvider.executeIfNotExecuted` (no renewal) | Keep |
| Truststore | JVM default | `TruststoreProvider` | Keep (it already works) |

## Findings

### HTTP client

Keycloak has a supported HTTP client:
`session.getProvider(HttpClientProvider.class).getHttpClient()`. It
exists in 26.0.8 and 26.8.2. It returns a shared Apache
`CloseableHttpClient`. The caller must not close it. The client uses
Keycloak's global settings:

- the truststore and the client keystore (mTLS);
- the proxy mappings (`spi-connections-http-client-default-proxy-mappings`);
- the pool size, the timeouts, and the connection TTL;
- tracing. When tracing is on (26.8.2), Keycloak selects the
  `opentelemetry` factory. It wraps the client with
  `ApacheHttpClientTelemetry`, so each request gets a client span and a
  `traceparent` header.

A request can set its own timeouts with `RequestConfig`, so the plugin
can keep its short timeouts for admin requests.

**The OAuth token request** uses `HttpClients.createDefault()`. That
client has no timeouts, no proxy, and no client keystore. It is one POST,
so it can move to `HttpClientProvider` with little risk.

**The SCIM requests** go through the SCIM SDK. The SDK builds its own
Apache client in `ScimHttpClient.getHttpClient()` and keeps it in a
private field. `ScimRequestBuilder` creates the `ScimHttpClient` in its
constructor. So the plugin cannot give the SDK Keycloak's client
without reflection. Three options:

- A. Keep the SDK client. In the `ConfigManipulator` that the plugin
  already uses, add Keycloak's proxy route planner, a request
  interceptor that writes the trace context, and the hostname policy.
  Small change. Each setting must be copied by hand.
- B. Subclass `ScimHttpClient` so `getHttpClient()` returns Keycloak's
  client, and set it into `ScimRequestBuilder` by reflection. All
  settings follow Keycloak. Fragile across SDK versions.
- C. Use the SDK for the SCIM model and JSON only, and send requests
  with Keycloak's client. All settings follow Keycloak. Large change:
  retries, auth refresh, and error mapping move into the plugin.

Recommendation: A now, and a design for C later if A is not enough.

Trust already works. Keycloak copies its truststore to the
`javax.net.ssl.trustStore` system property at startup
(`TruststoreBuilder`). The SDK's SSL context uses the JVM default trust
managers, which read that property.

Proxies do not work. The SDK calls `HttpClientBuilder.create()` without
`useSystemProperties()`, so it ignores the JVM proxy properties. It
also does not know Keycloak's proxy mappings. A deployment that needs a
proxy for outbound calls cannot reach its SCIM server.

### Secrets

The help text of `oauth-client-secret` says "Stored via Keycloak Vault
Provider where configured." No plugin code reads the vault. Keycloak
does not resolve `${vault.key}` in component config by itself. A
provider must call `session.vault().getStringSecret(value)`. The LDAP
provider does that for its bind credential. Today, a `${vault.key}`
value is sent to the token endpoint as-is. The same applies to
`auth-pass` for basic and bearer auth.

`session.vault()` exists in 26.0.8.

### Tracing

Spans use `GlobalOpenTelemetry.getTracer("keycloak-scim")`. Quarkus
registers its SDK as the global instance (`setResultAsGlobal`), so the
spans are exported. Keycloak 26.8.2 also has `TracingProvider`, but
26.0.8 does not. Keep `GlobalOpenTelemetry` while we support 26.0.8.

The gap is propagation. The plugin starts a client span but does not
write `traceparent` on the SCIM request. A SCIM server that traces
cannot link its spans to Keycloak's. Option A above fixes this with
`GlobalOpenTelemetry.getPropagators()`, which is in the OpenTelemetry
API and works on all supported versions.

### Metrics

`ScimClientMetrics` keeps counters in the JVM, and no endpoint shows
them. Keycloak's own providers (for example the LDAP provider and the
password provider) publish metrics through Micrometer's global
registry, `io.micrometer.core.instrument.Metrics`. Keycloak serves that
registry at `/metrics` when `metrics-enabled=true`. The plugin could
publish its request counts, latencies, back-pressure waits, and queue
depth there.

### Reconcile endpoint

The reconcile endpoint is a `RealmResourceProvider` under
`/realms/{realm}/`. It reads the bearer token, authenticates it, and
checks `manage-users` itself. `AdminRealmResourceProvider` (26.0.8 and
26.8.2) mounts an endpoint under `/admin/realms/{realm}/`. Keycloak then
does the admin authentication, and gives an `AdminPermissionEvaluator`
for the permission check. The URL would change, so this needs a
compatible path or a release note.

### Deprecated APIs

Compiling against 26.8.2 with `-Xlint:deprecation,removal` gives:

- `JpaEntityProvider.getEntities()`, marked for removal. Keycloak's
  javadoc says it "is ignored in production". Keep the method, but plan
  to drop the `@Override` when Keycloak removes it.
- `AuthenticationManager.AuthResult.getUser()`, marked for removal.
  The replacement `user()` does not exist in 26.0.8. Keep `getUser()`
  while we support 26.0.8. Moving to `AdminRealmResourceProvider`
  removes this call.
- `KeycloakContext.getRequestHeaders()`, deprecated. Use
  `getHttpRequest().getHttpHeaders()`, which exists in 26.0.8.
- commons-lang3 `StringUtils.equals`, deprecated. Not a Keycloak API.
  Use `Objects.equals` or `Strings.CS.equals`.

Nothing that the plugin uses was removed in 26.8.2.

### Keep

#### Worker threads

`ExecutorsProvider.getExecutor(name)` returns a plain `ExecutorService`.
`DefaultExecutorsProviderFactory` (26.8.2) builds it with
`Executors.newFixedThreadPool`, or with a `ThreadPoolExecutor` on an
unbounded `LinkedBlockingQueue`. The caller cannot set the queue or the
policy for a full queue.

The plugin's pool (`ScimDispatcher`) has a bounded `ArrayBlockingQueue`
(`scim.dispatch.queueCapacity`, default 256) and a blocking policy. When
a SCIM server is slow or down, the queue fills and callers wait, so
memory stays bounded. On Keycloak's executor, tasks would pile up in
the queue until the heap runs out.

A semaphore in front of Keycloak's executor could bound the open tasks.
That would give Keycloak's thread settings and its shutdown. But it
splits one mechanism over two places, and Keycloak's shutdown only calls
`shutdown()` while the session factory closes, so queued tasks would
fail anyway.

Keycloak's executor does have one thing the plugin's pool lacks: it
stops on shutdown. The plugin's threads are daemon threads, and no
`close()` stops or drains the pool. On a graceful stop, up to 256
queued tasks are lost: LDAP mapper sends, commit-time sends
(memberships, brokered logins, role changes), and bulk-lane creates.
Deletes are not queued; they are sent inside the delete's transaction.
A full sync repairs the lost work. A changed users sync repairs users
but not memberships. The plugin can add a bounded drain itself; see the
roadmap.

#### Sync lease

`ClusterProvider.executeIfNotExecuted(key, timeoutSeconds, task)` takes
a lock that expires after `timeoutSeconds`, runs the task, and removes
the lock (`InfinispanClusterProvider`, 26.8.2). Nothing renews the lock
while the task runs. So:

- a sync longer than the timeout loses the lock without notice, and a
  second node can start the same sync;
- a long timeout makes a crashed node block syncs for that whole time.

26.8.2 also has `DatabaseAwareClusterProvider`, which has the same
contract.

The plugin's `SyncLease` handles both cases. A heartbeat renews it every
30 seconds. Any node may take a lease whose last renewal is older than
120 seconds. A holder that cannot renew for 90 seconds stops itself. A
run that reports no progress for 10 minutes stops renewing. The lease
belongs to a run, not to a node. Its state is a row in the plugin's
table, so it works the same with or without Infinispan, on 26.0.8 and
26.8.2.

#### Internal SPIs

Keycloak logs that the plugin implements internal SPIs
(`jpa-entity-provider`, `realm-restapi-extension`, `ldap-mapper`,
`eventsListener`). No public SPI does the same work.

## Open questions

- Do we keep 26.0.8 support? `TracingProvider` and other newer APIs
  need 26.1 or later, or reflection.
- For option A, how do we read Keycloak's proxy mappings? They are SPI
  config of the `connectionsHttpClient` provider, not a public API.
  One way is to read the same config scope and use Keycloak's
  `ProxyMappings` class.
