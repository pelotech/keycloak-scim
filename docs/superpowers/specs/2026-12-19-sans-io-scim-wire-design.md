# Sans-I/O SCIM wire layer

Status: design, 2026-12-19. Builds on
[the Keycloak API evaluation](2026-12-19-keycloak-api-evaluation-design.md).

## Problem

The plugin sends SCIM requests through the SCIM SDK client
(`scim-sdk-client`). The SDK builds its own Apache HTTP client and keeps
it in a private field. So the plugin cannot use Keycloak's HTTP client,
and SCIM requests do not follow Keycloak's global settings:

- **Proxy.** The SDK ignores Keycloak's proxy mappings and the JVM proxy
  properties. A deployment that needs an outbound proxy cannot reach its
  SCIM server.
- **Tracing.** No `traceparent` header goes out. A SCIM server that
  traces cannot link its spans to Keycloak's.
- **mTLS and hostname policy.** Keycloak's client keystore and
  hostname verification policy do not apply. The plugin has its own
  system property for hostname checks.
- **Connection reuse.** Each `ScimClient` builds its own pool and closes
  it. Event-driven sends make a new `ScimClient` each time, so each send
  opens a new TCP and TLS connection.

Also, upstream issue Captain-P-Goldfish/SCIM-SDK#1016 proposes moving the
SDK client to Apache HttpClient 5. Keycloak's client is HttpClient 4.
That change would break the plugin's `ConfigManipulator` and make a
shared client impossible.

The plugin already owns the hard parts of the client: retries, auth
refresh, error mapping, back pressure, and spans. The SDK client adds
request building, response checks, and a transport we cannot configure.

## Decision

Split the SCIM client into two parts:

1. **A sans-I/O core** (`sh.libre.scim.wire`). Pure functions: build a
   request value from an operation, and parse a response value into a
   result. No sockets, no threads, no Keycloak types.
2. **A transport** that sends a request value with Keycloak's
   `HttpClientProvider` and returns a response value.

Keep `scim-sdk-common` for the SCIM model and JSON. Remove
`scim-sdk-client` at the end of the move.

Keep the core inside the plugin. Do not publish it as a library now. A
library needs its own releases and a stable API. If the package stays
clean and another project needs it, we can move it out later.

## The core

### Values

```java
enum WireOp { CREATE, REPLACE, PATCH, DELETE, GET, LIST, BULK }  // method + expected statuses
record WireRequest(WireOp op, String path, String body) {}
record WireResponse(int status, String body) {}

sealed interface WireResult<T> {
    record Ok<T>(int status, T resource) implements WireResult<T> {}
    record Rejected<T>(int status, ErrorResponse error, String body) implements WireResult<T> {}
    record Invalid<T>(int status, String reason, String body) implements WireResult<T> {}
}
```

- `Ok`: the status is the expected one, and the body parses.
- `Rejected`: the server answered with an unexpected status. `error` is
  the SCIM error body if it parses, else null.
- `Invalid`: the status is the expected one, but the response breaks a
  rule (a required header is missing, or the body is not JSON).

The path is relative to the component's base URL. The transport joins
them, and adds the headers (auth and Content-Type). The response keeps
no headers, because no check reads them (see below).

### Operations

One function pair for each operation the plugin uses:

| Operation | Request | Expected status |
| --- | --- | --- |
| Create | `POST /Users`, `POST /Groups` | 201 |
| Replace | `PUT /{type}/{id}` | 200 |
| Patch | `PATCH /{type}/{id}` | 200 or 204 |
| Delete | `DELETE /{type}/{id}` | 204 |
| Get | `GET /{type}/{id}` | 200 |
| List | `GET /{type}?startIndex=&count=` | 200 |
| Bulk | `POST /Bulk` | 200 |

The expected statuses are the SDK's (1.35.0 `isExpectedResponseCode`).
Keep them, so behavior does not change. A replace that returns 204 is a
failure today and stays one; that can be a later change.

### Rules to keep from the SDK

`ServerResponse` in the SDK decides success with three checks:

1. The status is the expected status for the operation.
2. Each required response header is present.
3. The body is empty or valid JSON.

The core keeps checks 1 and 3. It drops check 2. The plugin passes an
empty map as the required headers
(`ScimAuthHeaders.expectedResponseHeaders()` is never filled), and an
empty map turns the check off in the SDK. So the check never runs today.

The core parses the resource when the response is a success with a
non-empty body. On a failure it tries to parse a SCIM `ErrorResponse`
and keeps the raw body for logs.

Requests send `Content-Type: application/scim+json`, or the
component's `content-type` setting, plus the auth headers. The
transport adds them. The SDK sends `application/scim+json` and then adds
the configured Content-Type as a second header; the transport sends one
Content-Type header. The core does not know about OAuth.

### Patch and bulk

`Adapter.toPatchBuilder(ScimRequestBuilder, url)` returns the SDK's
`PatchBuilder`, which is in the client module. Change it to return a
`PatchOpRequest` from `scim-sdk-common`. The core serializes it.

Bulk keeps the plugin's batch size and its handling of each
operation's result. The core builds the `BulkRequest` and parses the
`BulkResponse`, both from `scim-sdk-common`. The plugin does not use the
SDK's automatic bulk splitting, so nothing is lost.

### List paging

The import reads the remote list with one `GET` and no paging. A large
SCIM server returns everything in one response, and the plugin holds it
in memory. The new list operation pages with `startIndex` and `count`,
and stops when `startIndex + itemsPerPage > totalResults` or a page is
empty. The page size is a setting with a default of 100.

This is needed anyway: the transport limits how much of a response it
reads (see Risks).

## The transport

```java
interface WireTransport {
    WireResponse send(WireRequest request, Timeouts timeouts);  // throws WireIOException (unchecked)
}
```

The Keycloak implementation:

- gets the client with `session.getProvider(HttpClientProvider.class).getHttpClient()`;
- never closes it, because Keycloak owns it;
- sets the timeouts on each request with `RequestConfig`, so admin
  requests keep their short budget and sync pages keep theirs;
- writes the trace context with `GlobalOpenTelemetry.getPropagators()`.
  This works on all supported versions. On 26.8.2 with tracing on,
  Keycloak's instrumented client also writes `traceparent`; it replaces
  the header, so there is no duplicate;
- maps `IOException` to `WireIOException`, and keeps the reason
  (connect timeout, read timeout, unknown host, TLS, other). The retry
  policy retries `WireIOException` as it now retries the SDK's
  `IORuntimeException`.

The transport has no retry of its own. Retries stay in `ScimClient`.

### The shared pool

Keycloak's client has one pool for all of Keycloak's outbound calls:
128 connections, 64 for each host, by default. A slow SCIM server could
hold many connections and slow down other calls, for example token
requests to an identity provider.

Choice: use Keycloak's client, and cap the plugin's open SCIM requests
on each node with a semaphore (`scim.http.maxConcurrent`, default 32).
A request that cannot get a permit within the pool-lease wait (1
second today) fails as a transient error, as a pool timeout does today.

Why not a separate pool: Keycloak's `HttpClientBuilder` can build one,
but the proxy mappings are config of another SPI, not a public API.
Keycloak adds its tracing wrapper only in its own factory. A separate
pool would copy Keycloak's settings by hand, which is the problem this
design removes.

The cap also bounds memory: at most 32 responses are read at the same
time, and the transport limits the size of each.

## The move

Each step is one PR. Each PR must not change what goes on the wire.

1. **Update the SDK** from 1.25.1 to 1.35.0. Done in #98.
2. **Add the core and the transport**, with unit tests. Nothing calls
   them yet.
3. **Move the OAuth token request** to Keycloak's HTTP client. It is a
   form POST, not a SCIM request, so it uses the client directly, not the
   SCIM transport. It gets the admin-request timeouts (connect 3 s, read
   10 s, lease 1 s); before, it had none.
4. **Move create, replace, patch, delete, and get** in `ScimClient`.
   Change `Adapter.toPatchBuilder` to return a `PatchOpRequest`.
   One wire change is deliberate: the SDK's builder chain added an empty
   operation (`{}`) to each group member PATCH. The new body leaves it out.
5. **Move bulk and the list import.** Add list paging. The import asks for
   pages of `sync-import-page-size` (default 100) and imports each page before it reads the next. A
   `DELETE_REMOTE` removes resources from the remote list, so the next
   start index moves back by the number of deletes on the page. Three
   small behavior changes come with it: a list page now uses the retry
   policy, a rejected page fails the import with a classified error, and a
   rejected `DELETE_REMOTE` counts as a failure, not as a removal.
6. **Remove `scim-sdk-client`**, `KeepAliveConfigManipulator`, the
   `scim.http.maxConnPerRoute` and `scim.http.maxConnTotal` properties,
   and the Bouncy Castle excludes in the build.
   `ScimClient.close()` goes too, because the client now holds nothing to
   release. The plugin JAR stops shipping Apache HttpClient, httpcore,
   commons-codec, and commons-logging; Keycloak provides them.

### Changes that users see

- SCIM requests use Keycloak's proxy mappings, truststore, client
  keystore, and hostname verification policy.
- `-Dscim.tls.insecureHostnameVerification` stops working. Use
  Keycloak's hostname verification policy instead. The upgrade notes
  must say this.
- `scim.http.maxConnPerRoute` and `scim.http.maxConnTotal` go away.
  `scim.http.maxConcurrent` replaces them. Keycloak's
  `spi-connections-http-client-default-*` options set the pool.
- SCIM requests carry `traceparent` when tracing is on.
- TLS 1.3 becomes possible. The SDK pins its TLS context to `TLSv1.2`;
  Keycloak's client uses the JVM's protocols.

These change behavior, so they ship in a minor release with upgrade
notes.

## Testing

- **Core:** unit tests for each operation, without HTTP. They cover the
  expected status, the three success rules, error body parsing, list
  paging, and bulk parsing. Before step 4, run the same cases through
  the SDK and compare the results, so the core is shown to match.
- **Transport:** unit tests against WireMock for timeouts, the
  semaphore, and the error mapping.
- **Integration:** the WireMock ITs check the wire format, and they
  must pass unchanged on 26.0.8 and 26.8.2 after each step. New ITs:
  - a proxy IT, with WireMock as the proxy, set through Keycloak's
    proxy mappings;
  - a `traceparent` IT, if the test Keycloak can start with tracing on.
    Otherwise a unit test of the propagation.
- **Performance:** run `RoleRefreshPerfTest` and the manual sync perf
  test at 1,000 and 5,000 users before step 4 and after step 6.
  Connection reuse across sends should make event-driven sends faster.
  A slower result blocks the move.

## Risks and open questions

- **Retries inside Keycloak's client.** Keycloak's `HttpClientBuilder`
  (26.0.8 and 26.8.2) does not set a retry handler, so Apache's default
  applies. It resends an idempotent request (PUT, DELETE, GET) up to 3
  times after an I/O error such as a dropped keep-alive connection. It
  does not resend after a timeout, a refused connection, an unknown
  host, or a TLS error. So the worst-case wait does not grow, but the
  server can see a PUT or DELETE more than once after a dropped
  connection. Both are idempotent, so this is accepted. POST and PATCH
  are not resent.
- **Response size limit.** Keycloak's limit (10 MB,
  `DEFAULT_MAX_CONSUMED_RESPONSE_SIZE`) applies only to the provider's
  helper methods, not to the raw client. The transport reads at most
  `getMaxConsumedResponseSize()` bytes of each body and fails the
  request if the body is larger. List paging keeps import pages small.
- **Two client spans on 26.8.2.** With tracing on, Keycloak's client
  adds its own client span under the plugin's span. Make the plugin's
  span `INTERNAL` when Keycloak's span is present, or accept two spans.
- **`ScimAuthHeaders.expectedResponseHeaders()`** is dead code. Remove it
  in step 6.
- **Patch size.** Resolved. The SDK 1.35.0 can split large PATCH
  requests (`maxPatchOperationsPerRequest`), but the default is 0 (no
  split) and the plugin does not set it. The core does not split.
- **The SDK at 1.25.1 versus 1.35.0.** Resolved: #98 updated the SDK
  to 1.35.0, so the rules above match the code that runs.
