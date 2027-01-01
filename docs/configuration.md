# Configuration reference

This page lists every setting this plugin exposes. For each setting, it
gives the type, the default value, and any interaction with other
settings.

The plugin adds five things to a Keycloak realm:

1. A **SCIM provider component** (a User Federation entry, providerId
   `scim`). Add one per remote SCIM server. Most settings live here.
2. A **`scim-ldap-sync` LDAP mapper**, attached to an LDAP User
   Federation provider. It has no settings of its own. When attached,
   it turns on propagation for LDAP-imported users.
3. A **`scim` event listener**, registered on the realm.
4. A **reconcile route on the admin API**,
   `/admin/realms/{realm}/scim/...`. It takes query parameters, not
   stored settings.
5. **User attributes** that the plugin reads (to let an operator opt a
   user out) and writes (to track when it last saw a user).

The plugin also reads JVM-level **system properties** to tune build and
runtime behaviour.

## Supported Keycloak versions

The plugin supports the latest Keycloak minor version and the three minor
versions before it. Today that is 26.5 to 26.8. A minor plugin release can
raise the oldest supported version. Its release notes say so. CI tests the
oldest supported version and the latest version. Plugin 2.0 needs Keycloak
26.5 or later. On an older Keycloak, stay on plugin 1.11.x.

## SCIM provider component

Add this component through the Admin Console: *User Federation → Add →
scim*. You can also add it through the admin REST API: send
`POST /admin/realms/{realm}/components` with
`providerType=org.keycloak.storage.UserStorageProvider` and
`providerId=scim`. You can edit most settings later. When you do, the
`onUpdate` hook reschedules timers as needed.

The admin form shows the settings in the order of this page. Each label
starts with its area, for example "Users: update method". The tables
below give the setting key, which you use in realm JSON, Terraform, and
the REST API.

The setting keys changed in version 2.0. 3.0 does not read the old
keys. See [Upgrading the SCIM setting keys](upgrading-config-keys.md)
for the old names and what to change.

### Checks on save

Keycloak runs the plugin's checks each time a component is saved: from
the admin console, the admin REST API, Terraform, and a realm import. A
bad value stops the save with HTTP 400 and a message that names the key.

Some checks run on each save. The newer checks run only when their value
changes in that save, so an old stored value does not block a change to
another field. On create, every value counts as changed, so all checks
run. The tables below give the checks for each setting.

### Connection

| Key | Type | Default | What it does |
| --- | --- | --- | --- |
| `endpoint` | string | *required* | The base URL of the SCIM 2.0 server, for example `https://identity.example.com/scim/v2`. The server must expose `/Users`, `/Groups`, `/ServiceProviderConfig`, `/Schemas`, and `/ResourceTypes` below it. It must be an absolute `http` or `https` URL with a host. |
| `content-type` | list | `application/scim+json` | The Content-Type of requests that have a body. Options: `application/scim+json`, `application/json`. Use `application/json` only if the server rejects `application/scim+json`. |
| `auth-method` | list | `none` | How the plugin signs in to the SCIM server. Options: `none`, `basic`, `bearer`, `oauth-client-credentials`. Use `none` only for local development. |
| `auth-basic-username` | string | — | The username for `basic`. Required when `auth-method` is `basic`. |
| `auth-basic-password` | secret | — | The password for `basic`. Required when `auth-method` is `basic`. Accepts a [vault reference](#vault-references). |
| `auth-bearer-token` | secret | — | The static token for `bearer`. Required when `auth-method` is `bearer`. Accepts a [vault reference](#vault-references). |
| `auth-oauth-token-url` | string | — | The OAuth 2.0 token endpoint, for example `https://keycloak.example.com/realms/main/protocol/openid-connect/token`. When `auth-method` is `oauth-client-credentials`, set this or `auth-oauth-issuer-url`. This setting wins when you set both. It must be an absolute `http` or `https` URL with a host. |
| `auth-oauth-issuer-url` | string | — | The OpenID Connect issuer, for example `https://keycloak.example.com/realms/main`. Used only when `auth-oauth-token-url` is empty. The plugin reads the token endpoint from the discovery document. See [OAuth 2.0 client credentials](#oauth-20-client-credentials). It must be an absolute `http` or `https` URL with a host. |
| `auth-oauth-client-id` | string | — | The OAuth client ID. Required when `auth-method` is `oauth-client-credentials`. |
| `auth-oauth-client-secret` | secret | — | The OAuth client secret. Required when `auth-method` is `oauth-client-credentials`. Accepts a [vault reference](#vault-references). |
| `auth-oauth-scope` | string | — | Optional. Scopes, separated by spaces. When set, the plugin sends it as the `scope` parameter of the token request. When empty, the plugin sends no `scope`. |
| `auth-oauth-client-auth` | list | `basic` | How the token request sends the client ID and secret. Options: `basic` (`client_secret_basic`, in an `Authorization` header), `post` (`client_secret_post`, in the form body). |
| `test-connection-on-save` | boolean | `false` | A one-time action, not a setting. When on, the save first tests the connection with the settings of the save. A failed test stops the save. The plugin never stores this key. See [Test from the admin console](#test-from-the-admin-console). |

The plugin ignores the fields of the methods that `auth-method` does not
select.

**Secrets.** Keycloak masks the three secret settings as `**********` in
admin REST GET responses and in a partial export. To keep a stored
secret, send `**********` back unchanged in an update. Keycloak then
keeps the stored value. On create, the plugin rejects the literal value
`**********`, because it is not a real secret. A full `kc.sh export`
still writes all settings in clear text.

#### Vault references

The three secret settings accept a reference to the
[Keycloak vault](https://www.keycloak.org/server/vault), for example
`${vault.scim-token}`. The plugin reads the vault each time it builds
the credential, so a changed vault secret is used from the next request.
For `oauth-client-credentials`, the plugin reads the vault each time it
asks for a new token. A value that is not a vault reference is used as
it is.

Keycloak stores the reference, not the secret. So a full `kc.sh export`
writes only the reference.

The save does not read the vault. When the vault has no value for the
reference, each request fails, and Keycloak logs an error that names the
setting and the reference. The plugin never sends the reference as a
credential.

With the file vault (`--vault=file --vault-dir=<dir>`), the secret for
`${vault.scim-token}` in realm `myrealm` is the file
`<dir>/myrealm_scim-token`. Write each `_` in the realm name or the key
as `__`.

#### OAuth 2.0 client credentials

When `auth-method` is `oauth-client-credentials`, the plugin gets a
bearer token from the token endpoint. It sends the token as
`Authorization: Bearer <token>` on each SCIM request.

**Setup steps:**

1. Set `auth-method` to `oauth-client-credentials`.
2. Set `auth-oauth-client-id` to the client ID registered on the
   authorization server.
3. Set `auth-oauth-client-secret` to the matching client secret.
4. Set `auth-oauth-token-url` to the full token endpoint URL, for
   example
   `https://keycloak.example.com/realms/main/protocol/openid-connect/token`.
   Or leave it empty and set `auth-oauth-issuer-url`, for example
   `https://keycloak.example.com/realms/main`. The save fails if both
   are empty, or if a set URL is relative or has no host.
5. Optionally, set `auth-oauth-scope` to a list of scopes, separated by
   spaces. When it is empty (the default), the plugin sends no `scope`
   parameter in the token request.
6. Optionally, set `auth-oauth-client-auth` to `post` if the
   authorization server accepts only `client_secret_post`.

**Token request format.** The plugin sends a `POST` to the token
endpoint with:

- `Authorization: Basic <base64(URLEncode(clientId):URLEncode(clientSecret))>`,
  using RFC 6749 §2.3.1 `client_secret_basic` client authentication.
  With `auth-oauth-client-auth` set to `post`, the request has no
  `Authorization` header. The body then also carries `client_id` and
  `client_secret` (`client_secret_post`).
- Body `grant_type=client_credentials` (plus `scope=…` when set).
- A `traceparent` header when a trace is active, as on the SCIM
  requests.

**Find the token endpoint by discovery.** When `auth-oauth-token-url`
is empty, the plugin sends a `GET` to
`<auth-oauth-issuer-url>/.well-known/openid-configuration` before the
first token request. It removes a final `/` from the issuer before it
adds this path. The plugin then checks the document:

- The `issuer` in the document must equal `auth-oauth-issuer-url`
  exactly. This is the OpenID Connect Discovery 1.0 rule.
- The `token_endpoint` must be an absolute `http` or `https` URL with
  a host.
- The document must be 256 KiB or smaller.

A failed discovery fails the token request. The same retry applies as
for the token request. Each node keeps the found token endpoint for the
component until the component changes or is deleted.

**Token cache.** The plugin caches tokens in a JVM-wide map, keyed by
SCIM component ID. So all concurrent SCIM requests for a given
component share a single bearer header. It uses the cached entry until
`expires_in − 30s` has elapsed. At that point, the next request
triggers a fresh token fetch: a lazy refresh with a 30-second skew. If
an operator edits any component field, or deletes the component, the
plugin invalidates the cached token for that component immediately.

**On-401/403 retry.** If the SCIM server returns 401 or 403, the
plugin invalidates the cached token and fetches a fresh one from the
token endpoint. It then retries the SCIM operation exactly once. This
handles short-lived token revocations or clock-skew edge cases,
without manual intervention.

**What is not supported for `oauth-client-credentials`.** Each omission
below is deliberate. The team considered each one and deferred it until
there is a concrete need:

- **No `private_key_jwt` or mTLS bearer** (RFC 8705).
- **No `audience` request parameter.** Keycloak does not honour
  `audience` in the client_credentials request body. Configure
  audience restrictions through a token mapper on the Keycloak client
  instead.
- **No proactive refresh ahead of expiry.** Refresh is lazy: the
  plugin fetches a new token only when the cached one has expired, or
  when it receives a 401/403. This matches the SCIM-5xx no-retry gap
  below.
- **No retry on token-endpoint 5xx.** A failed token fetch surfaces
  as an error on the calling SCIM operation, matching the no-retry
  policy for SCIM-server errors.

### Users

| Key | Type | Default | What it does |
| --- | --- | --- | --- |
| `users-enabled` | boolean | `true` | When on, the plugin sends user changes to the SCIM server: admin events, LDAP imports, and SCIM sync. Turn it off for a groups-only server, or to pause user sends during maintenance. It does not choose which users are sent. |
| `users-required-role` | string | — | Optional. Leave empty to send all users. When set, the plugin sends only users who have this realm role, on events and on sync. The role can come directly, from a group, or from a composite role. The role must exist when you save. If someone deletes the role later, the plugin sends no users and logs a warning. To leave out one user or group, set its `scim-skip` attribute to `true`. |
| `users-username-source` | list | `username` | The Keycloak field that becomes the SCIM `userName`. Options: `username`, `email`. With `email`, a user who has no email gets the username. |
| `users-update-method` | list | `put` | How the plugin updates a user that exists on the server. Options: `put`, `patch`. `put` sends the whole user. `patch` sends a PATCH that replaces `externalId`, `userName`, `displayName`, `name.givenName`, `name.familyName`, `emails`, `active`, and the extension attributes. An attribute with no value is left out. A PATCH does not send `roles`, so a component that sends [SCIM roles](#scim-roles) must use `put`. When the server's `/ServiceProviderConfig` says `patch.supported: false`, the plugin sends PUT. See [The server's /ServiceProviderConfig](#the-servers-serviceproviderconfig). |
| `users-patch-changed-only` | boolean | `true` | With `users-update-method=patch`: a PATCH sends only the attributes that changed since the last PATCH, and a `remove` for each attribute that is gone. See [PATCH only changed attributes](#patch-only-changed-attributes). |
| `users-create-on-update` | boolean | `false` | When on, an eligible interactive update of a user with no mapping sends `POST /Users`. This includes a disabled user, with `active: false`. When off, a missing mapping is an error (`InconsistentScimMappingException`). The server can already have this user, so check how it treats a repeated create first. See [recovery scenarios](missing-user-mappings.md#which-operations-can-provision-a-user). |
| `users-removal` | list | `deactivate` | What the plugin does on the server when a user is deleted in Keycloak. Options: `deactivate`, `delete`. See [When a user is removed](#when-a-user-is-removed). |
| `users-adopt-on-conflict` | list | `external-id` | What the plugin does when a user create gets HTTP `409`, because the server already has the user. Options: `external-id`, `external-id-or-username`, `off`. See [When a create gets 409](#when-a-create-gets-409). |
| `users-extension-attributes` | multivalued string | — | Keycloak user attributes to send as SCIM extension attributes, one row for each attribute. See [Extension attributes](#extension-attributes). |
| `users-bulk-create` | boolean | `false` | When on, the plugin sends user creates from LDAP (a sync or a first login) in SCIM `/Bulk` requests. See [Bulk creates](#bulk-creates). |
| `users-bulk-replace` | boolean | `true` | When on, a SCIM sync (full, changed users, or role refresh) sends its user replaces in SCIM `/Bulk` requests. See [Bulk replaces](#bulk-replaces). |
| `if-match` | boolean | `true` | When on, a PUT or a PATCH of a user or a group sends `If-Match` with the server's last version of the resource, so that the plugin sees changes that were made on the server. Needs `etag.supported=true` from the server. Applies to groups too, to a PUT or a PATCH in a `/Bulk` request, and to a PATCH of group members. After a `412`, a PATCH is full. An answer to a PATCH with no version (for example `204`) makes the plugin read the resource for its version, which is one more request. 3.0 merged `replace-if-match` and `patch-if-match` into this setting. See [Changes made on the server](#changes-made-on-the-server). |
| `users-bulk-delete` | boolean | `true` | When on, the reconciler sends its user removals (`DELETE`, or a deactivate) in SCIM `/Bulk` requests. See [Bulk removals](#bulk-removals). |
| `users-bulk-batch-size` | whole number | `20` | The most user operations in one `/Bulk` request (creates, replaces, and removals). The plugin caps it at the `maxOperations` that the server gives in `/ServiceProviderConfig`. See [The server's /ServiceProviderConfig](#the-servers-serviceproviderconfig). It must be 1 or more. See [Bulk creates](#bulk-creates). |

`users-enabled` and `groups-enabled` apply on their own, for each SCIM
component, to admin events, LDAP imports, and SCIM sync. The
`users-create-on-update` setting needs `users-enabled`. It does not
recover mappings during LDAP re-imports, and it does not change which
users an export sync creates.

Even with `users-create-on-update` off, review the
[upgrade impact](missing-user-mappings.md#upgrade-impact-even-with-recovery-off)
for create response IDs, duplicate mappings, and membership order.

#### When a create gets 409

A `409` on a user create means that the server already has the user. For
example, a retried `/Bulk` request sends a create that the server applied
before it failed. With `users-adopt-on-conflict` set to `external-id`
(the default), the plugin then sends
`GET /Users?filter=externalId eq "<Keycloak user id>"&count=2`. The
plugin sets `externalId` to the Keycloak user id, so a match is a user
that this Keycloak user made. With `external-id-or-username`, and no
match by `externalId`, or when the server rejects the `externalId`
lookup, the plugin also sends a lookup by `userName`. Use
it only when no other system writes users to this server: a match by
`userName` can link the wrong account.

The plugin adopts the server user only when all these are true:

- The lookup lists exactly one user, and that user has the value the
  plugin asked for. `userName` compares without case.
- The server user has an `id`.
- Its `externalId` is empty or is this Keycloak user id.
- No other mapping of this component points to that server user.

Then the plugin saves the mapping and sends a replace (`PUT`, or `PATCH`
with `users-update-method=patch`), so the server user matches Keycloak.
The adopt counts as a create. Otherwise the create fails as before, and
a WARN names the reason. Each `409` costs at most two lookups. Each
lookup uses the create retries, so a server that fails with `5xx` gets
more than two `GET` requests. The
`keycloak_scim_requests_seconds` timer records them with
`operation=find`. With `off`, a `409` is a failure.

If the replace fails, the create counts as failed. A sync and the
`/Bulk` lane keep the mapping. The outbox keeps it too. The body hash
stays empty, so the next send or the next changed users sync sends the
user.

Two nodes can create the same user at the same time. One gets `201`, the
other gets `409` and adopts. Both then save the same mapping, and one
commit fails on the duplicate key. In a sync page or a `/Bulk` batch,
that failure rolls back the other mappings of the same transaction. The
next sync repairs them: their creates get `409`, and the plugin adopts
the server users.

A group create that gets `409` follows the same rules, with the setting
`groups-adopt-on-conflict`. The plugin sets a group's `externalId` to the
Keycloak group id, so the first lookup is
`GET /Groups?filter=externalId eq "<Keycloak group id>"&count=2`. With
`external-id-or-display-name`, the second lookup is by `displayName`, and
compares without case. Two Keycloak groups can have the same name under
different parents, and many servers do not keep group names unique. So
use it only when group names are unique and no other system writes
groups to this server. After the adopt, the plugin sends the group with
its full member list, as a sync does: one `PATCH` that replaces the
members, or a `PUT` with `groups-update-method=put`. This covers admin
events and the sync group stage. The LDAP membership path also adopts,
but it only saves the mapping: it does not read the group's members,
because that can import LDAP users again. Members that only the server
has stay there until a sync sends the group.

#### When a user is removed

`users-removal` accepts only the exact values `deactivate` and `delete`.
The save rejects any other value. A value stored by an older version can
still be wrong. The plugin reads any value other than `delete` as
`deactivate`, and logs a warning once for each component.

With `deactivate` (the default), the plugin never hard-deletes users.
A deactivated user can come back under the same remote id. A deleted
user cannot, so only an exact `delete` deletes. Every deprovisioning
path (any user delete that the [scim event listener](#scim-event-listener)
sees, and the LDAP reconciler) marks the remote user inactive and keeps
the local mapping.

With `delete`, the plugin sends `DELETE /Users/{id}` and drops the local
mapping. This was the default in version 1.8.0 and earlier.

With `users-update-method=put` (the default), deactivation sends a
`GET /Users/{id}`, then a `PUT /Users/{id}` of the fetched resource with
`active: false`. If the GET already shows the user as inactive, the
plugin sends no PUT. With `users-update-method=patch`, it sends a single
`PATCH` that replaces `active`. A 404 on any call means the resource is
already gone from the SCIM server, so the plugin treats the deprovision
as complete.

The GET-then-PUT path sends back only what the GET returned. If your SCIM
server leaves stored attributes out of its GET response, the PUT can
clear them. Such a server should use `users-update-method=patch`, so that
deactivation changes only `active`.

The plugin records each deactivation locally, in the `DEACTIVATED_AT`
column on the mapping row. Because of this record:

- The reconciler skips users that are already deactivated on later
  passes. It sends no repeated writes and no HTTP calls on each pass for
  these users.
- An export sync (`sync-export`) also skips deactivated mappings. A local
  copy that still exists is not proof that the user is back.
- An import (`sync-import-mode` other than `off`) neither deletes nor
  re-imports inactive, unmatched remote users while this mode is active.

Reactivation targets the same remote resource. Say the mapping is retained
and the user reappears, for example the directory entry returns. The
plugin sends the update to the same `/Users/{id}`, with `active: true`. If
someone deletes and re-creates the Keycloak account itself, the plugin
sends the user as a fresh `POST /Users`. Identity continuity then depends
on the SCIM server matching the existing deactivated user by `userName`
and returning the same resource ID. Treat `externalId` as advisory here:
it is the Keycloak internal ID, and it changes in this case. When a create
response returns a resource ID that matches a retained deactivated
mapping, the plugin purges the stale mapping.

Switching back to `delete` re-enables deletes. Previously deactivated
mappings lose their skip protection and go through the reconciler's normal
absence checks, like any other mapping. In practice, this deletes them on
the SCIM server, because the conditions that caused deactivation still
hold.

Groups are not affected. SCIM groups have no `active` attribute, so group
deletions always go out as `DELETE /Groups/{id}`. User *disable* is also
not affected. It already goes out as an ordinary update with
`active: false`.

#### Bulk creates

With `users-bulk-create` on, the outbox sender puts user **create**
operations into SCIM `/Bulk` requests, instead of one `POST /Users` for
each user. This applies to every create in the outbox: LDAP imports,
and users that an admin or a flow creates.

- The plugin caps `users-bulk-batch-size` at the server's
  `maxOperations`. See
  [The server's /ServiceProviderConfig](#the-servers-serviceproviderconfig).
- A server that says it has no `/Bulk` gets one `POST /Users` per user.
- When the server rejects the whole request with a `4xx` other than
  `429`, or a `501`, or answers a `2xx` with no body that parses, the
  plugin creates each user of that batch with its own `POST /Users`.
  After a `404`, `405` or `501`, the next batches skip `/Bulk` for one
  hour. If a single create then fails with a `5xx`, a `429` or a
  transport error, the rest of the batch is not sent.
- A `5xx` or a `429` for the whole request, or a transport error after
  the retries, fails the creates of that batch. Their outbox rows wait
  for their backoff, and the next try sends them again. A user that the
  server created in the first try has a mapping, so the next try skips
  it.
- The plugin retries the whole request after a `5xx` or a transport
  error. A server that applied some creates before it failed sees them
  again, and can answer `409` for them. The plugin then adopts the
  existing server user. See [When a create gets 409](#when-a-create-gets-409).
- One outbox pass reads at most 100 rows of one component. It sends
  their creates in requests of at most `users-bulk-batch-size`. So a
  value above 100 sends no larger requests for creates.
- Only the outbox uses `/Bulk` for creates. For the replaces
  of a SCIM sync, see [Bulk replaces](#bulk-replaces). Delete and
  membership operations still go one at a time.

Bulk mode helps most against a slow SCIM server or one with high
latency. Against a fast local server it can be a little slower than one
request at a time (see `docs/performance.md`). This is why
`users-bulk-create` is off by default. `users-bulk-replace`,
`users-bulk-delete`, and `groups-bulk-delete` are on by default since
3.0, because each falls back to one request per user when the server
has no `/Bulk`.

#### Bulk replaces

With `users-bulk-replace` on, a SCIM sync of the users (full, changed
users, or role refresh) puts its user **replaces** into SCIM `/Bulk`
requests of at most `users-bulk-batch-size` operations, instead of one
`PUT /Users/{id}` for each user. With `users-update-method=patch`, the
operations are `PATCH`.

- The sync thread sends the requests inside the sync page. So the sync
  result, `sync-on-failure`, the sync lease and the page time limit
  work as without the setting. A batch does not cross a page.
- A failed operation does not stop the others. Only the users that the
  server accepted store their body hash. The next changed sync sends
  the failed users again.
- A `404` for one operation sends that user again on its own. As
  without the setting, the plugin creates the user again.
- A server that says it has no `/Bulk` gets one request per user, and
  no `/Bulk` request. The batch size is capped at the server's
  `maxOperations`. See
  [The server's /ServiceProviderConfig](#the-servers-serviceproviderconfig).
- When the server rejects the whole request with a `4xx` other than
  `429`, or a `501`, the plugin sends the users of that batch one at a
  time. So a server without `/Bulk` still gets every change. After a
  `404`, `405` or `501`, the next batches skip `/Bulk` for one hour. A
  `413` (request too large) only falls back for that batch, so every
  batch costs one refused request and then one request per user. This
  is slow. Lower `users-bulk-batch-size` if you see it. A `5xx` or a
  `429` fails each user of the batch.
- Creates do not change. They still go one at a time, or in `/Bulk`
  requests from the outbox with `users-bulk-create`.
- Group sends do not use `/Bulk`.
- The sync uses a 10-second read timeout. Set `users-bulk-batch-size`
  so that the server can answer one batch in that time.

#### Bulk removals

With `users-bulk-delete` on, the reconciler puts its user removals into
SCIM `/Bulk` requests of at most `users-bulk-batch-size` operations,
instead of one request for each user.

- With `users-removal=delete`, each operation is a `DELETE`. With
  `users-removal=deactivate`, each operation is a `PATCH` that sets
  `active` to `false`.
- The deactivate `PATCH` changes only `active`, so it goes in `/Bulk`
  also with `users-update-method=put`, when the server's
  `/ServiceProviderConfig` says `patch.supported: true`. Without that,
  a deactivate with `put` needs a `GET` of each user first, so it still
  goes one user at a time.
- Each batch runs in one worker task and one transaction. The batches
  run in parallel on `dispatch-threads` threads, as the single removals do.
- A `2xx` or a `404` for one operation removes the mapping (delete), or
  flags it as deactivated. Any other result keeps the mapping, and the
  next reconcile tries the user again.
- A `5xx`, a `429`, or a transport failure for the whole request keeps
  every mapping of the batch. The next reconcile tries again.
- Any other `4xx`, or a `501`, sends the users of the batch one at a
  time. After a `404`, `405` or `501`, the next batches skip `/Bulk`
  for one hour. A server that says it has no `/Bulk` gets one request
  per user. See [The server's /ServiceProviderConfig](#the-servers-serviceproviderconfig).
- With `groups-bulk-delete` on, the reconciler sends its group
  `DELETE`s in `/Bulk` requests in the same way, with the same batch
  size. Without it, each group gets one `DELETE`.
- A single `DELETE` that gets `404` also removes the mapping, with or
  without this setting. Before 2.1, the mapping stayed, and each
  reconcile sent the `DELETE` again.

### The server's /ServiceProviderConfig

The plugin reads `GET {endpoint}/ServiceProviderConfig` (RFC 7643,
section 5) before it first needs the answer: before the first `/Bulk`
request, the first PATCH, the first lookup after a `409`, or the first
import page. It sends
the same auth headers and uses the same timeouts as other requests. It
keeps the result on each node for one hour. A change of `endpoint`
reads the document again. Each read also goes to the database, so the
[status](#status-endpoint) of each node shows the newest read.

The document wins over the component settings:

| Field | What the plugin does |
|---|---|
| `bulk.supported` is `false` | User creates, replaces, and removals go one at a time. The plugin sends no `/Bulk` request. |
| `bulk.maxOperations` above 0 | The batch size is the smaller of `users-bulk-batch-size` and `maxOperations`. |
| `bulk.maxPayloadSize` above 0 | The plugin splits a batch, so that each `/Bulk` request stays under this many bytes. |
| `patch.supported` is `false` | Changes go out as PUT, also when `users-update-method` or `groups-update-method` is `patch`. The plugin logs a WARN each time it reads the document. With `groups-update-method=patch` turned off this way, the membership of a federated group does not propagate. See [LDAP federation support](ldap-federation-support.md). |
| `filter.supported` is `false` | A create that gets `409` does not look up the server resource, so it is not adopted. The plugin logs a WARN each time it reads the document. |
| `filter.maxResults` above 0 | A lookup asks for at most this many resources. With `1`, the plugin uses `totalResults` to see a second match, and does not adopt. |
| `etag.supported` is `true` | With `if-match=true` (the default), a PUT or a PATCH sends `If-Match`. See [Changes made on the server](#changes-made-on-the-server). Without `true`, the plugin sends no `If-Match`. |
| `sort.supported` is `true` | The import (`sync-import-mode`) asks for its pages sorted by `id` (`sortBy=id&sortOrder=ascending`), so each page continues where the last one stopped. Without it, RFC 7644 does not promise one order across requests, and the import can skip users. |

- A field that the document does not have counts as "the document does
  not say". Then the component settings decide, as before 2.1. The
  `bulk` limits count only when `bulk.supported` is `true`.
- The read fails: the component settings decide, and the plugin tries
  `/Bulk` and falls back as described above. It logs the failure once,
  and reads the document again after one hour.
- A `/Bulk` request that gets `404`, `405` or `501` marks the component
  as "no `/Bulk`" for one hour, also when the document said yes.
- A server whose document is wrong: name the field in the node option
  `service-provider-config-ignore` (see [Node settings](#node-settings)).
  The plugin then ignores that field on this node.

### PATCH only changed attributes

With `users-update-method=patch`, a PATCH replaces each user attribute
that has a value, also the ones that did not change. So it overwrites
server edits to those attributes, and an attribute that Keycloak no
longer has (for example a removed email) stays on the server.

With `users-patch-changed-only=true`:

- The plugin stores, for each user, a short hash of each attribute that
  the last PATCH sent, in `SCIM_RESOURCE.PATCH_STATE`. It stores no
  values.
- The next PATCH sends a `replace` only for an attribute whose value
  changed, and a `remove` for an attribute that the last PATCH sent and
  Keycloak no longer has.
- When nothing changed, the plugin sends no request.
- The first PATCH of each user is full: after a create, after a
  deactivate, or for a user that the plugin has no state for yet.
- A `/Bulk` replace (`users-bulk-replace`) sends a full PATCH, and
  stores its state.
- A save that turns the setting on, sets `users-update-method=patch`
  with it on, or changes `endpoint`, clears the stored states of the
  component. The states are not kept while the setting is off, so they
  can be old.

Limits:

- An attribute that does not change in Keycloak is not sent again. A
  change made on the server to it stays until Keycloak changes it, or
  until the next full sync. With `if-match=true` (the default) and a
  server that has ETags, the server change gives a `412`, and the PATCH
  after it is full. See [Changes made on the server](#changes-made-on-the-server). A full sync clears the stored states of the
  component first, so each of its PATCHes sends all attributes. A
  changed-users sync sends only the changes.
- A component with many extension attributes can have a state longer
  than 4,000 characters. The plugin then stores no state, and each PATCH
  of that user is full.

### Changes made on the server

Keycloak is the source of the data. By default, a PUT replaces the
server resource and overwrites a change that someone made on the server,
with no sign. With `if-match=true` (the default since 3.0), and
`etag.supported=true` from the server, the plugin sees these changes,
for a PUT and for a PATCH.

1. The plugin keeps the server's version of each resource (its
   `meta.version`, an ETag), from the answer to each create and replace.
2. A PUT (or a PATCH) of a user or a group sends that version in
   `If-Match`. In a `/Bulk` request, the operation sends it in `version`.
3. If the resource changed on the server, the server answers `412`. The
   plugin then reads the resource, logs a WARN with the old and new
   versions, and counts the conflict in `keycloak_scim_conflicts_total`.
   A `412` in a `/Bulk` answer sends that user again in a request of its
   own, which does these steps.
4. The plugin sends the PUT once more, with the new version. So the
   Keycloak state still wins, and the conflict is visible. A PATCH is
   sent again in full, also with `users-patch-changed-only`, so that each
   attribute gets the Keycloak value.

If the read gets `404`, the plugin re-creates the resource, as after a
PUT that gets `404`. If the second PUT also gets `412`, the send fails as
any other rejected send.

Limits:

- A PATCH sends `If-Match` only with `if-match` on.
- A PATCH of members (a membership change, the members after a group
  create, or the more member PATCHes of a large group) sends `If-Match`
  with `if-match` on. After a `412`, the plugin sends the same
  member change again with the new version: an add or a remove of a
  member is right for any server state. The plugin keeps the version
  from each answer, so the next PUT or PATCH sees no conflict.
- A server that answers a member PATCH with `204` gives no version. The
  plugin does not read the group for it, because that read holds all
  its members. So the next write sends no `If-Match`. After the last
  PATCH of a large group, the plugin reads the version, as after a user
  PATCH.
- A deactivate (`users-removal=deactivate`) sends no `If-Match`, and
  clears the version.
- When the answer to a `/Bulk` operation has no `version`, the plugin
  clears the version, and the next write sends no `If-Match`.
- The plugin reads `meta.version` in the body, not the `ETag` header.
  RFC 7644 (section 3.14) says that both have the same value.
- A server that changes a resource by itself, for example the `groups`
  of a user after a membership change, also gives a conflict. The count
  then includes changes that no person made.
- A resource that the plugin has no version for yet, for example one
  that was created before you turned the setting on, gets a PUT with no
  `If-Match`. Its answer gives the version for the next PUT.

### Groups

| Key | Type | Default | What it does |
| --- | --- | --- | --- |
| `groups-enabled` | boolean | `true` | When on, the plugin sends groups and group membership changes: create, update, and delete events, and membership changes. Turning it off does not stop user changes. |
| `groups-name-regex` | string | — | Optional Java regular expression. It must match the whole group name. Leave empty to send all groups. See [Group filters](#group-filters). |
| `groups-under` | string | — | Optional group name, or a full path that starts with `/`, for example `/customers`. The plugin sends only groups below this group, not the group itself. Leave empty to send all groups. See [Group filters](#group-filters). |
| `groups-update-method` | list | `patch` | How the plugin sends group changes. Options: `patch`, `put`. See below. When the server's `/ServiceProviderConfig` says `patch.supported: false`, the plugin sends PUT. See [The server's /ServiceProviderConfig](#the-servers-serviceproviderconfig). |
| `groups-bulk-delete` | boolean | `true` | When on, the reconciler sends its group `DELETE`s in SCIM `/Bulk` requests, with the batch size `users-bulk-batch-size`. See [Bulk removals](#bulk-removals). |
| `groups-adopt-on-conflict` | list | `external-id` | What the plugin does when a group create gets HTTP `409`, because the server already has the group. Options: `external-id`, `external-id-or-display-name`, `off`. See [When a create gets 409](#when-a-create-gets-409). |
| `groups-coalesce-seconds` | string | `0` | `0` sends each membership change on the next outbox pass. A whole number from 1 to 60 collects the changes to one group for up to this many seconds, and sends them together. See [Collected membership changes](#collected-membership-changes). |
| `drift-check-interval-seconds` | string | `0` | `0` runs no timed drift check. A whole number of `300` or more runs the check at that interval, on one node. The check changes nothing. See [Run the check in the background](#run-the-check-in-the-background). |
| `groups-patch-batch-size` | string | `100` | The most members in one group PATCH. Applies to collected membership changes (`groups-coalesce-seconds` above 0), to a sync that sends a whole group, and to a group create: the POST holds at most this many members, and PATCHes add the rest. Used only with `groups-update-method=patch`. A whole number greater than zero. |

With `groups-update-method=patch` (the default), a group update sends a
PATCH, and a membership change sends a PATCH for one member when both
mappings exist. LDAP group membership needs `patch`.

With `put`, a group update and a membership change send the whole group
with all its members. A `put` repairs drift on the server, but its size
grows with the group. If the server answers a PUT with 405 Method Not
Allowed, the plugin uses PATCH instead. With `put`, the plugin does not
send group membership from a federated (LDAP) provider. See
[LDAP federation support](ldap-federation-support.md).

#### Collected membership changes

By default, each membership change sends one request. If you add 4,500
users to one group, the plugin sends 4,500 group requests. With
`groups-coalesce-seconds` above 0, the plugin collects the changes:

- All membership changes go into the [outbox](#the-outbox) in the
  transaction of the change, with or without a wait.
- The outbox sender waits `groups-coalesce-seconds` after the first
  change to a group, and then sends all changes to the group that it has
  (at most 100 rows of the component in one pass).
- The sender sends the state that the database has at send time. A
  member gets an add, and a user who is not a member gets a remove. A
  user who joined and left in the wait gets nothing.
- With `patch`, one PATCH has one `add` with all added members, and one
  filtered `remove` for each removed member. The plugin splits it into
  PATCH requests of at most `groups-patch-batch-size` members. With
  `put`, the plugin sends one PUT with the whole member list.
- RFC 7644 makes a PATCH atomic, so one unknown member can fail it. If
  the server answers 400 or 409, the plugin sends the members one at a
  time. A member that still fails is logged and skipped. A 404 for the
  group drops the changes. A 429, a 5xx, or a transport failure after
  three tries stays in the outbox, and a later pass tries again.
- A group whose members Keycloak reads from LDAP gets its changes one at
  a time, in order.
- The changes of all nodes go into one outbox, and one node sends them
  all. So the changes to one group are sent in order, one request after
  the other, also when two nodes change one membership at the same
  moment.

With 100 joins in one second, `groups-coalesce-seconds=1` sent 1 PATCH
instead of 100 (`ScimGroupMembershipBurstPerfTest`).

### The outbox

The changes that the `scim` listener sees go into the outbox table
`SCIM_OUTBOX`, in the transaction of the Keycloak change: admin and
account changes, internal membership and role events, user deletes,
brokered logins, and workflow steps. The `scim-ldap-sync` mapper puts
its imports there too. A rollback writes nothing. The change survives
a crash or a restart of the node, so a stopping node has no queue to
send first. A sync, the reconciler, and Send now do not use the outbox.

- One node sends the rows of one component: the node that holds the
  component's outbox lease (columns on `SCIM_SYNC_LEASE`). It renews the
  lease each 10 s. When a node stops, it gives back its leases, and
  another node takes them. A lease that is not renewed for 60 s is free.
- After a pass that sent rows, the next pass starts at once. While rows
  only wait for `groups-coalesce-seconds`, the sender looks each second,
  and up to each 5 s when there are none. A membership row that still
  waits is not read, so it does not hold back the other rows. A commit on the node that
  holds the lease wakes it at once.
- The rows of one user or group become one send, from the Keycloak state
  at send time. One resource goes to one of the `dispatch-threads`
  worker threads, so its sends never overlap.
- A pass sends user and group updates first, then membership changes,
  then deletes. With `users-bulk-create`, the user creates of a pass go
  in `/Bulk` requests. See [Bulk creates](#bulk-creates).
- A send gets three tries. After that, the rows wait: 1 s, 2 s, 4 s, and
  so on, up to 5 minutes. After 10 failed sends, the rows are `failed`,
  and no pass sends them again. A transient failure (a `429`, a `5xx`
  other than `501`, or no connection) allows 288 more sends, which is
  about one more day at the 5 minute wait. So a server outage of some
  hours does not make rows `failed`. See [Failed outbox rows](#failed-outbox-rows). An error inside the plugin that is only
  logged counts as sent, as before.
- When a send fails after a `429` or `503` answer with a `Retry-After`
  header, all ready rows of the component wait that long, at most
  5 minutes. So the sender does not send more calls to a server that
  asked it to stop for a time. The rows of the failed resource wait at
  least their backoff.
- While a resource cannot be sent, the sender keeps only the rows that
  change the result, so that the table does not grow with each change.
  A send that works also removes the older rows of the resource that it
  covers.


### Failures during admin changes

The plugin always keeps the Keycloak change. An admin or account change
goes into the [outbox](#the-outbox) in its transaction, and the outbox
sends it after the commit. The person does not wait for the SCIM server.
A send that fails stays in the outbox, and a later pass tries again.

- 3.0 removed `admin-on-failure`. A failed send no longer undoes the
  change. See [Upgrading to 3.0](upgrading-to-3.0.md).
- Two admin changes to one user can no longer reach the server in the
  wrong order. Each send reads the Keycloak state at send time, and one
  node sends the rows of a component.
- A user create can get a `201 Created` and then fail on the SCIM
  server. The user stays in Keycloak, and the outbox tries the create
  again. [Send now](#send-one-user-or-group-now) sends one user at once, inside the
  request, and returns the result.

### Sync

The plugin implements `ImportSynchronization`, so this component appears
under *User Federation → Periodic Sync*. These settings control what a
manual or scheduled sync of *this SCIM provider component* does: how the
plugin syncs with the SCIM server. They do not control LDAP federation
sync. The LDAP component controls that.

| Key | Type | Default | What it does |
| --- | --- | --- | --- |
| `sync-import-mode` | list | `off` | What a sync does with the users and groups on the server. Options: `off`, `match-only`, `create-local`, `delete-remote`. `match-only` links each remote resource to the local one with the same username or email, and changes nothing else. `create-local` also creates a local resource for each remote one with no match. `delete-remote` also deletes each remote resource with no match. Choose `delete-remote` only when Keycloak is the source of truth. |
| `sync-import-page-size` | integer | `100` | How many resources the import asks for in each page of the server's list (`startIndex` and `count`). Set it at or below the server's page limit. A server may send fewer, and the import then reads on from where the page stopped. |
| `sync-export` | boolean | `false` | When on, a sync sends every eligible local user and group to the server. This can create enabled users that have no mapping, whatever the value of `users-create-on-update`. The group stage sends each group with all its members, for both values of `groups-update-method`. Use it with `sync-import-mode=off` for an export-only sync. |
| `sync-export-changed-groups` | boolean | `true` | When on, the changed users sync also sends each new group and each group whose name or members changed. Turn it off for a deployment with very large groups that change often. Then the changed users sync sends no groups, as in 1.x. |
| `sync-export-page-size` | integer | `50` | How many users, or groups, the export sends in each transaction. A failure costs one page, not the whole run. This is also how many throttled users in a row stop the run. |
| `sync-export-page-max-seconds` | integer | `45` | The longest time for one export page, checked between users. A page that reaches it saves its work, and the next page continues. It must be less than 300, Keycloak's default transaction timeout. |
| `sync-on-failure` | list | `auto` | What a sync does when one resource fails. Options: `auto`, `continue`, `stop`. See below. |

The three numbers must be whole numbers greater than zero. The save
rejects any other value. A value stored by an older version can still
be unusable. At sync time, the plugin then uses the default and logs a
warning that names the component and the bad value.

`sync-on-failure` values:

- `auto` (default): skip the resource and go on after a bad mapping,
  bad data, a 4xx response, or a 429 throttling response. Stop the run
  if the server cannot be reached or returns a 5xx, because every
  remaining resource would fail the same way. Against a SCIM server that
  throttles all the time, `auto` retries and skips one resource after
  another. The sync can then take much longer to finish, instead of
  failing fast.
- `continue`: always skip the failed resource and go on.
- `stop`: stop at the first failure of any kind.

`sync-on-failure` applies to both the import and the export part of a
sync. A sync never undoes resources it already applied. It only
skips or stops.

`sync-import-mode` is `off` and `sync-export` is off by default. If you
start a sync of this component while both are off, the sync does nothing
and returns an empty result. The plugin logs a line to say so, because
an empty result alone looks the same as a sync that ran and found no
work.

#### Periodic sync and role refresh

Keycloak has two periodic sync types for this component, under *User
Federation → Periodic Sync*. With `sync-export=true` they do different
work:

| Sync type | What it sends | Suggested period |
| --- | --- | --- |
| *Full sync* | Every eligible user, then the import stages, then every group with its members | Once a day |
| *Changed users sync* | New users, and mapped users whose SCIM body changed. Then new groups, and mapped groups whose name or members changed. No import | Every 15 minutes |

- The syncs are the safety net for changes that no event sends: a role
  change that a node did not send before it stopped, a change by a
  workflow step or another provider on Keycloak 26.5. See
  [SCIM roles](#scim-roles).
- The changed users sync compares each mapped user's SCIM body with a hash
  of the last body sent. With no change, it sends nothing. When most
  bodies change, for example after a change to `users-extension-attributes`
  or a plugin upgrade, it costs the same as a full sync.
- A group's hash covers its name and the remote IDs of its members. Each
  membership change clears the group's hash, in a short transaction
  after the change commits. So after any membership change, the next changed users sync
  sends that group once more, also when the changes cancel out. That send
  repairs the group if a send was lost or arrived out of order. The clear
  writes each mapping row of the group once per transaction, whatever the
  number of members that the transaction changes. It does not lock the
  rows during the change, so concurrent changes to one group do not wait
  for each other. If the node stops between the commit and the clear, the
  next full sync sends the group.
- A changed users sync that runs while a membership send is still in
  flight can store the hash before the send arrives. If that send carries
  an old state, the server keeps it until the next membership change of
  the group or the next full sync.
- A group send carries the whole member list. With `groups-update-method=put`,
  it is one PUT. With `patch`, it is one PATCH that replaces `displayName`,
  `externalId`, and `members`. A group with 10,000 members gives a body of
  about 1 MB.
- Neither sync sends a group whose members Keycloak reads from LDAP: a
  group under the groups path of an LDAP group mapper in `READ_ONLY` or
  `LDAP_ONLY` mode. The database does not hold all of those members, so a
  send would remove the others on the server. The `scim-ldap-sync` mapper
  sends those memberships.
- The first changed users sync after an upgrade to 2.0 sends every group
  once, because no group has a hash yet.
- The changed users sync does not use Keycloak's last sync time. Keycloak
  stores no modified time on a user, so the hash is the only way to find
  changed users.
- A full or manual sync sends each eligible user. It can undo changes that
  someone made directly on the SCIM server. The changed users sync cannot,
  because its hash still matches. It stores the hash of the body for each
  user that it creates or replaces.
- Both syncs and the role refresh read the enabled users, and the disabled
  users that already have a mapping. So a user disabled without an event
  gets `active: false` at the next sync. A disabled user with no mapping
  is never created.
- The changed users sync takes the same lease as a full sync. If another
  run holds it, the changed users sync is skipped until its next period.
- A role refresh holds the lease of the component while it runs. If it
  holds the lease when the periodic sync starts, Keycloak skips that
  periodic sync until its next period.

#### How the export pages through users

The export commits one page of users per transaction, instead of sending
every user in a realm in a single transaction. A failure costs only the
page it happened in. Pages already committed keep their SCIM mappings.

The plugin reads users from Keycloak's local user table, in username
order, one page at a time. Compared to earlier versions, this changes
what the export does:

- **Service accounts are not exported.** Earlier versions sent enabled
  service-account users. The plugin leaves them out now. Their existing
  SCIM records stop receiving updates, but the plugin does not delete
  them.
- **The export only examines users with a local row.** LDAP federation
  must run with `Import Users = ON`, which the plugin already requires
  (see [LDAP federation support](ldap-federation-support.md)). The export
  no longer imports directory users it has never seen. LDAP
  synchronization does that, and the `scim-ldap-sync` mapper sends them
  from there.
- **Removing users is the reconciler's job.** The plugin skips a user
  whose directory entry is gone, when Keycloak's user cache does not have
  them. If the cache still has the user, the plugin sends them as an
  ordinary update, and the reconciler deprovisions them later. In that
  case, the plugin may send attribute values stored locally, rather than
  current directory values.
- **Skipped users no longer count as updated.** Earlier versions counted
  a user excluded by `scim-skip` or `users-required-role` in the sync
  result's `updated` total. The plugin no longer counts them. What the
  plugin actually sends does not change.
- **An export that stops early now reports a failure.** Earlier versions
  did not flag this in the result. The sync result now records a failure.
  The log names the cursor where the run stopped, and the reason.
- **Groups export in pages too.** The group stage reads the group IDs of
  the realm in order, with the same page size and page time limit. One
  query reads the members of a group. It loads no user, so it cannot start
  an LDAP import. Memory holds one page of groups and one member list.

**Transaction timeout.** Paging does not let you lower it. Keycloak wraps the
whole sync in a transaction of its own. It cancels that transaction at the
global timeout, even though the transaction sits idle while the pages run
underneath it. A sync that outlasts the timeout still sends every user and
keeps every mapping the pages committed, but Keycloak still reports the sync
as failed. Keep the timeout above the time a full sync takes. Paging is not a
way to shorten it.

What paging changes is the cost of a failure. Pages that already committed
keep their SCIM mappings, so a re-run repeats work instead of starting from
nothing.

**Retry and timeouts during a sync.** Every part of a sync retries a failed
call up to 3 times, as an interactive event does. Background calls make
10 attempts. Backoff starts at 500 ms and grows to a 5 second cap.
A `Retry-After` header can make one wait longer, up to 5 seconds during
a sync. See [What's NOT configurable](#whats-not-configurable-by-design).

Only the export pages that send users use shorter HTTP timeouts:

- 1 second to wait for a pooled connection.
- 3 seconds to connect.
- 10 seconds per read.

Import and the group export keep the normal 30-second timeouts. Import
reads a whole remote list in one response, which can take longer than a
single send.

A deployment whose SCIM server takes more than 10 seconds to answer one
write will see failures during an export. It will not see those failures
on other paths. Check this first if failures rise after an upgrade.

**Throttling (HTTP 429).** A single 429 does not stop a run under
`sync-on-failure=auto`. The retry already backs off, and one throttled
response does not mean the SCIM server is down. But `sync-export-page-size`
throttled users in a row does stop the run. This stops the run from
walking the whole population against a SCIM server that throttles every
request, for no result. The streak carries across pages, and resets on
any send, skip, or failure of another kind.

**A sync never undoes.** It only skips or stops, as `sync-on-failure`
says.

**One sync per component at a time.** A run takes a lease on its component
before it starts and renews it every 30 seconds. A second sync of the same
component, from the scheduler or from an admin, is refused at once and
reports "Synchronization ignored as it's already in progress". A refused
scheduled sync runs at its next period. Two SCIM providers in one realm may
sync at the same time.

Keycloak has its own sync lock, which refuses a second sync with the same
message. The lock ends when the sync ends, or after 30 seconds, whichever
comes first. On Keycloak 26.5 and later, the limit is the component's full
or changed sync period when that period is longer than 30 seconds, for a
periodic sync and for a sync that an admin starts. The limit cannot be
configured. The lease protects a run that outlasts Keycloak's lock.

A lease outlives a crashed node by at most two minutes. A run that makes no
progress for ten minutes stops renewing, so a run hung in a call that
never returns loses its lease in the same way. No manual step clears a
lease.

During a rolling upgrade, nodes on the old version take no lease and can
still overlap with any run. Upgrade every node.

**What to check on the first run after upgrading.** A few behaviors change
without any configuration change:

- Service accounts are no longer exported. Check whether any deployment
  relied on that.
- The export no longer imports directory users it has never seen. On any
  realm that relied on the export to pull new users in, make sure LDAP
  synchronization is scheduled and the `scim-ldap-sync` mapper is
  attached.
- The sync result's `updated` count may fall on realms that use
  `scim-skip` or `users-required-role`. What the plugin sends does not
  change.
- An export that stops before it reaches all the realm's users now
  reports a failure, with the reason in the log. Check the log, not only
  the result counters.

### LDAP reconciler

The LDAP reconciler is an opt-in periodic task that sends LDAP deletions
to the SCIM server. It works around Keycloak issue
[#35235](https://github.com/keycloak/keycloak/issues/35235). See
`docs/ldap-federation-support.md` for the design, and
`docs/performance.md` for scale numbers.

| Key | Type | Default | What it does |
| --- | --- | --- | --- |
| `ldap-reconciler-enabled` | boolean | `false` | When on, a periodic task removes from the server each mapped user who is gone from Keycloak, or whose `ldap-federation-last-seen` attribute is older than the stale time. Most deployments on Keycloak versions without the issue do not need it. `users-removal` decides between deactivate and delete. |
| `ldap-reconciler-interval-seconds` | integer | `86400` (24 hours) | How often the task runs, in seconds, as Keycloak's federation sync (`fullSyncPeriod`) is set. |
| `ldap-reconciler-stale-threshold-seconds` | integer | `172800` (48 hours) | A user whose `ldap-federation-last-seen` attribute is older than this counts as gone. |
| `ldap-reconciler-max-removal-percent` | integer, 1 to 100 | `10` | The most users, or the most groups, that one pass may remove, as a percent of the mapped users or groups that the pass checks. A pass that would remove more, and more than 10, removes nothing. See [The guard against mass removal](#the-guard-against-mass-removal). |

**Checks on save**, when `ldap-reconciler-enabled=true`:

- Both the interval and the stale time must be positive integers.
- The stale time must be greater than the interval.
- For each LDAP federation in the realm with a positive
  `fullSyncPeriod`, the stale time must be greater than that
  federation's sync period. Otherwise the reconciler would delete
  users that the federation did not have time to see again.

### SCIM roles

The plugin fills the SCIM `roles` attribute of a user from Keycloak
roles. This is not a component setting. To send a role, set the role
attribute `scim` to `"true"` on that role. The marker applies to every
SCIM component in the realm.

- The plugin sends each marked role as `{"value": "<role name>"}`. It
  does not send `type`, `display`, or `primary`.
- The plugin sends every marked role that a user has. This includes
  direct role mappings, roles from every group of the user and from every
  parent group, and roles inside composite roles. Realm roles and client
  roles both count. A role name appears once, even if two roles have the
  same name.
- User creation, including recovery, sends `roles` in the POST. Later
  PUTs replace the entire user, including roles. A user PATCH does not
  send `roles`. Keep `users-update-method=put` to send role changes after
  creation.

These changes send the user at once:

- A realm role or a client role is granted to or removed from the user.
- The user is added to or removed from a group that gives a marked role.
  The group can give the role directly, through a parent group, or
  through a composite role.

On a role-bearing group addition, the user update runs before the membership
write so that the group can use a newly provisioned ID. On removal the
group write runs first and the user update cannot recover a missing mapping.
A plain group addition never triggers user provisioning. See
[group membership scenarios](missing-user-mappings.md#group-membership).

These changes can affect many users. They do not send users in the admin
request. They request a **role refresh** instead:

- A role is granted to or removed from a group.
- A realm role or a client role changes. This includes its `scim`
  attribute, its composites, and its deletion.
- A group is moved under a new parent, or to the top level.
- A group is deleted.
- A client is deleted.

A group rename or an attribute change does not request a role refresh.
The plugin sends roles by name, so these changes cannot change a role.

A role refresh works as follows:

- It runs about `role-refresh-delay-seconds` after the first request
  (default 60 seconds). This is a [node setting](#node-settings). A request that comes before the refresh starts
  joins it. So many changes in a short time make one refresh.
- It runs for each SCIM component with `enabled=true` and
  `users-enabled=true`. It runs even if `sync-export` is `false`.
- It skips unmapped users. It sends mapped users whose SCIM body changed
  since the last refresh. The plugin stores a hash of the last body on the
  mapping of each user. A mapped update can still recreate a remote
  resource after HTTP 404.
- An event that sends a user marks that user for the next role refresh.
  The next refresh sends that user again.
- One thread on each node runs the refreshes for all components. The
  refresh uses the same page settings, error handling, and lease as a
  periodic sync.
- It skips disabled users that have no mapping, as a periodic sync does.
  It sends a disabled mapped user with `active: false` when its body
  changed.
- A refresh that stops on an error does not try again on its own. The
  users it did not reach wait for the next role refresh or the next
  periodic sync.

For the time a role refresh takes, see
[Role refresh](performance.md#role-refresh) in the performance notes.

These changes make no admin event:

- LDAP mappers
- identity provider mappers (group memberships are sent, and a brokered
  login sends a changed user, see
  [scim event listener](#scim-event-listener))
- workflow steps and other providers (a direct role change is sent, and a
  workflow step on Keycloak 26.6 and later, see
  [scim event listener](#scim-event-listener))
- a client deleted through dynamic client registration
- realm imports and partial imports
- direct database edits

The server gets such a change at the next write of the user or at the next
periodic sync. A node keeps pending role refreshes in memory. If a node
stops before its refresh runs, that change also waits for the periodic
sync. See [Sync](#sync) for the daily periodic sync.

### Group filters

Two settings limit which groups the plugin sends:

- `groups-name-regex` (form label "Groups: send only groups whose name
  matches") checks the group name.
- `groups-under` (form label "Groups: send only groups under") checks
  where the group is in the hierarchy.

When both are set, a group must pass both to be sent. Each check counts
on its own in the skip decision:

```text
# Send only groups under Customers whose name starts with "acme-"
groups-under      = Customers
groups-name-regex = acme-.*
```

**Where the filters apply.** The filters run on every send path:

- **Admin REST events.** Group create and update events check the group
  before the plugin sends it to the SCIM server.
- **Group membership changes.** When a user joins or leaves a group, the
  plugin checks the group. If the group does not pass, the plugin does
  not send the membership PATCH.
- **LDAP federation import.** Group sends during LDAP user import
  (`scim-ldap-sync` mapper) check the filters before each group
  operation.
- **Export sync (`sync-export`).** The group stage skips each group that
  does not pass.

**Delete behavior.** The filters stop only *new outbound state*. If a
group was sent before a filter was set (or made narrower), its
`SCIM_RESOURCE` mapping still exists. An admin delete of that group then
sends `DELETE /Groups/{id}` whatever the filters say, because the mapping
shows that the group was sent. The filters stop only create and update
operations.

**Membership backfill.** The plugin does not send later the memberships
that a filter skipped. If you remove or widen a filter, or create a
group or move a group under the container, run a sync with
`sync-export` on. That sends the missing groups and membership state to
the SCIM server.

#### Name filter: `groups-name-regex`

The value is a Java regular expression. Leave it empty (the default) to
send all groups. When it is set, the plugin sends only groups whose name
matches the pattern.

**Matching.** The pattern must match the whole group name, as
`String.matches(pattern)` does in Java:

| Pattern | Matches | Does not match |
| --- | --- | --- |
| `engineering` | `engineering` | `engineering-leads`, `uk-engineering` |
| `engineering.*` | `engineering`, `engineering-leads` | `uk-engineering` |
| `.*engineering.*` | `engineering`, `engineering-leads`, `uk-engineering` | `ops` |
| `^(eng\|ops).*` | `engineering`, `ops-leads` | `finance` |

**Checks on save.** The save rejects a pattern that is not a valid
regular expression, such as `[unclosed`. A pattern that is not blank must
also match at least one group in the realm, including nested groups.
Create or import a matching group before you set the filter. These
checks run on each save, also on a realm import. They do not run when a
group is renamed or deleted later.

**Examples:**

Send only groups whose name starts with `team-`:
`groups-name-regex = team-.*`

Send only groups named exactly `engineering` or `operations`:
`groups-name-regex = engineering|operations`

Send all groups (the default; leave the field empty):
`groups-name-regex =`

#### Hierarchy filter: `groups-under`

The value is a **group name** or a **full group path** that starts with
`/`. When it is set, the plugin sends only groups below a matching
container, at any depth. It does not send the container itself. Leave it
empty (the default) to send all groups.

**Checks on save.** A value that is not blank must match the exact,
case-sensitive name or full path of a group in the realm, including
nested groups. The plugin trims spaces around the value. The value is
not a regular expression. If no group matches, the save fails. Create or
import the container group first. This check runs on each save, also on
a realm import. It does not stop a later rename or delete of the group.

**Matching.** After the trim, a value that starts with `/` is compared
with the full Keycloak group path of each ancestor. Any other value is
compared with `GroupModel.getName()` of each ancestor, at any level. Both
comparisons are exact and case-sensitive. They are not prefix matches or
regular expressions. The plugin does not remove a trailing slash. It
walks up from the group's parent through `getParent()` until it finds a
match or reaches the top:

| Group | Setting value | Result |
| --- | --- | --- |
| `Customers` (top-level) | `Customers` | **skipped** — the container itself is not sent |
| `acme-corp` (child of `Customers`) | `Customers` | sent |
| `acme-corp-admins` (grandchild of `Customers`) | `Customers` | sent |
| `rbac-admins` (child of `RBAC-Groups`) | `Customers` | **skipped** — no matching ancestor |
| `top-level-group` (no parent) | `Customers` | **skipped** — no ancestors |
| `/customers/customer1/team-a` | `/customers/customer1` | sent |
| `/customers/customer1/team-a/subteam` | `/customers/customer1` | sent |
| `/customers/customer1` | `/customers/customer1` | **skipped** — the container itself |
| `/customers/customer10/team-a` | `/customers/customer1` | **skipped** — different container |
| `/other/customers/customer1/team-a` | `/customers/customer1` | **skipped** — different full path |

**Examples.**

Send only groups below `Customers`:
`groups-under = Customers`

Send only groups below the container at `/customers/customer1`:
`groups-under = /customers/customer1`

Send all groups (the default; leave the field empty):
`groups-under =`

### Extension attributes

`users-extension-attributes` maps Keycloak user attributes to SCIM
extension-schema attributes. The plugin sends them on create, update,
export, and `/Bulk` creates. By default, the component has no rows.

**Row grammar.** One row for each attribute:

```text
<keycloakAttr> = <scimSchemaUrn>:<attr> [; type=<t>] [; multi]
```

- `<keycloakAttr>`: the name of the Keycloak user attribute to read.
- `<scimSchemaUrn>:<attr>`: the target SCIM extension schema URN and
  attribute name, separated by the last `:`. The plugin supports both
  the IETF Enterprise User extension
  (`urn:ietf:params:scim:schemas:extension:enterprise:2.0:User`) and
  custom URN schemas.
- `type=<t>` (optional): converts the string attribute value before
  the plugin writes it. Types: `string` (default), `boolean`,
  `integer`, `decimal`, `dateTime`, `reference`. Enterprise User fields
  must use `string` (the default; do not set `type=`).
- `multi` (optional): reads all attribute values through
  `UserModel.getAttributes()` and writes a JSON array. Not allowed on
  Enterprise User fields.

The `type=…` and `multi` modifiers can come in either order, separated
by `;`. The plugin ignores blank rows. The save rejects a malformed row.
If a bad row reaches runtime anyway, the plugin skips it, logs a WARN,
and treats the whole table as empty.

**Enterprise User fields.**

| Enterprise User field | Description |
| --- | --- |
| `employeeNumber` | Employee number (string) |
| `costCenter` | Cost centre (string) |
| `organization` | Organisation name (string) |
| `division` | Division name (string) |
| `department` | Department name (string) |

The plugin maps only these five Enterprise User fields. The SCIM SDK
exposes only these five, so the plugin does not support the rest of
RFC 7643 §4.3.

**Examples.**

```text
# Enterprise User extension (field must be type=string; no 'multi')
kcDept = urn:ietf:params:scim:schemas:extension:enterprise:2.0:User:department

# Custom schema: boolean attribute
kcActive = urn:example:custom:2.0:User:active ; type=boolean

# Custom schema: multivalued string attribute
kcLabels = urn:example:custom:2.0:User:labels ; multi
```

**The source attribute must exist on the user.** A row only *forwards* a
Keycloak user attribute. It does not create one. On Keycloak 25 and
later, the realm's declarative **User Profile** drops any attribute it
does not know. So each `<keycloakAttr>` you map must be allowed. Do one
of these:

- Declare it in the realm User Profile.
- Set the realm's **unmanaged attribute policy** to allow it, for
  example `ENABLED`.

Otherwise the attribute reads back empty, and the plugin sends nothing.
Fill in the values through your LDAP or federation attribute mappers,
the admin API, or user-profile inputs. See
[Headless / automated provisioning](#headless--automated-provisioning)
for how to do both steps through realm configuration.

## Headless / automated provisioning

You can configure everything above without the Admin Console. The SCIM
provider is an ordinary **User Storage Provider component**
(`providerType=org.keycloak.storage.UserStorageProvider`,
`providerId=scim`). Its settings form a map of `key → list-of-strings`.

> **The one gotcha:** `users-extension-attributes`, and any other
> multivalued setting, is a **list**. Put **one mapping row per array
> element**. The plugin reads a single newline-joined string as one
> malformed row. It rejects malformed rows when you save the component
> (`ComponentValidationException` → **HTTP 400**), so a bad mapping
> fails your pipeline fast, instead of shipping silently.

### Realm import JSON

Put the settings under the realm's `components`, keyed by provider
type:

```json
{
  "realm": "myrealm",
  "components": {
    "org.keycloak.storage.UserStorageProvider": [
      {
        "name": "scim",
        "providerId": "scim",
        "config": {
          "endpoint": ["https://identity.example.com/scim/v2"],
          "auth-method": ["bearer"],
          "auth-bearer-token": ["${SCIM_TOKEN}"],
          "users-enabled": ["true"],
          "users-extension-attributes": [
            "employeeId = urn:ietf:params:scim:schemas:extension:enterprise:2.0:User:employeeNumber",
            "dept = urn:ietf:params:scim:schemas:extension:enterprise:2.0:User:department",
            "active = urn:example:custom:2.0:User:active ; type=boolean",
            "roles = urn:example:custom:2.0:User:roles ; multi"
          ]
        }
      }
    ]
  }
}
```

Import it with `kc.sh start --import-realm` (file in
`/opt/keycloak/data/import/`), with `kc.sh import --file …`, or with
`POST /admin/realms/{realm}/partialImport`.

### kcadm CLI

A multivalued setting takes a JSON array literal:

```bash
kcadm.sh create components -r myrealm \
  -s name=scim -s providerId=scim \
  -s providerType=org.keycloak.storage.UserStorageProvider \
  -s 'config.endpoint=["https://identity.example.com/scim/v2"]' \
  -s 'config.auth-method=["bearer"]' \
  -s 'config.auth-bearer-token=["'"$SCIM_TOKEN"'"]' \
  -s 'config.users-extension-attributes=["dept = urn:ietf:params:scim:schemas:extension:enterprise:2.0:User:department","active = urn:example:custom:2.0:User:active ; type=boolean","roles = urn:example:custom:2.0:User:roles ; multi"]'
```

To change mappings on an existing provider: run
`kcadm.sh get components/<id>`, edit the array, then run `kcadm.sh
update components/<id> -s 'config.users-extension-attributes=[…]'`.

### Admin REST API

```http
POST /admin/realms/{realm}/components
Content-Type: application/json

{
  "name": "scim",
  "providerId": "scim",
  "providerType": "org.keycloak.storage.UserStorageProvider",
  "config": {
    "endpoint": ["https://identity.example.com/scim/v2"],
    "auth-method": ["bearer"],
    "auth-bearer-token": ["…token…"],
    "users-extension-attributes": [
      "dept = urn:ietf:params:scim:schemas:extension:enterprise:2.0:User:department",
      "active = urn:example:custom:2.0:User:active ; type=boolean"
    ]
  }
}
```

To update: `GET` the component, change `config.users-extension-attributes`,
then send `PUT /admin/realms/{realm}/components/{id}`.

### The other two pieces, headlessly

- **Event listener** (admin-REST / self-service propagation): add
  `scim` to the realm's `eventsListeners`. In realm JSON, set
  `"eventsListeners": ["jboss-logging", "scim"]`. With kcadm, run
  `kcadm.sh update events/config -r myrealm -s
  'eventsListeners=["jboss-logging","scim"]'`.
- **scim-ldap-sync mapper** (LDAP-import propagation): add a
  `ComponentRepresentation` with
  `providerType=org.keycloak.storage.ldap.mappers.LDAPStorageMapper`,
  `providerId=scim-ldap-sync`, and `parentId` set to your LDAP
  provider's component ID. It has no settings of its own.

### Source-attribute prerequisite (Keycloak 25+)

For extension-attribute mappings, and for the `scim-skip` opt-out, the
realm User Profile must allow the underlying Keycloak user attribute.
Otherwise the plugin silently drops it. Headlessly, either declare each
attribute in the User Profile, or enable unmanaged attributes. To do
this, send `PUT /admin/realms/{realm}/users/profile` with an `UPConfig`
body containing `"unmanagedAttributePolicy": "ENABLED"` (other values:
`ADMIN_VIEW`, `ADMIN_EDIT`).

## scim-ldap-sync LDAP mapper

Attach this mapper to an LDAP User Federation provider through *User
Federation → (LDAP provider) → Mappers → Add → scim-ldap-sync*. **It
has no settings of its own.** Its presence is the configuration: when
attached, LDAP-imported users propagate to every SCIM provider
component in the realm that has `users-enabled=true`.

The mapper records each imported user in the [outbox](#the-outbox), in
the import transaction. The outbox sender sends the user after the
commit: a create on the first import, else a replace. It also sends the
groups that the user joined or left since the last import, as
single-member PATCHes. The mapper can provision users on first import.
It never recovers missing mappings on re-import, including manual full
sync. To provision existing
users in bulk, see [LDAP imports and SCIM refresh](missing-user-mappings.md#ldap-imports-and-scim-refresh).

This mapper also stamps the `ldap-federation-last-seen` attribute on
every imported user. The reconciler uses this attribute.

Every LDAP federation provider whose users should propagate to SCIM
needs this mapper. Without it, only admin-REST and self-service events
propagate, through the event listener.

## scim event listener

Enable this listener through *Admin Console → Realm Settings → Events
→ Config → Event Listeners*, or through the realm configuration, by
including `scim` in `eventsListeners`.

**It has no settings of its own.** When enabled, the listener catches
admin-REST and self-service user, group, and membership events, and
sends them to every configured SCIM provider component. It also catches
role, role mapping, and client events. Direct user role changes trigger
an immediate update. Changes affecting many users can request a
[role refresh](#scim-roles).

**Group memberships from any source.** The listener also catches Keycloak's internal group membership events. These
fire for every membership change, not only for the admin API. Examples:
an identity provider mapper in `FORCE` mode, a workflow `join-group` or
`leave-group` step, or another provider. The listener records each
change in the [outbox](#the-outbox), in the transaction of the change,
and the outbox sender sends it after the commit. A join and a leave of
the same group in one transaction
send nothing. When the group grants a SCIM role, the plugin also updates
the user. The realm must use the `scim` listener.

- An admin API change fires both an admin event and an internal event.
  Both record the same change, so it is sent once.
- LDAP imports are not sent a second time either. The `scim-ldap-sync`
  mapper records their memberships in the outbox itself.
- A failure after the commit stays in the outbox, and a later pass tries
  again. See [The outbox](#the-outbox).

**Role changes and workflow steps.** Keycloak fires internal events for
these changes. The workflow step event exists from Keycloak 26.6. The
plugin finds it at startup and uses it when it exists:

| Change | Keycloak version | When the plugin sends |
| --- | --- | --- |
| A direct role grant or revoke on a user, from any source | All supported versions | After the transaction commits |
| A workflow step on a user | 26.6 and later | At once, because the step has already committed |

- The plugin sends the user only if its SCIM body changed. A role that no
  SCIM role depends on, or a step that changes nothing, sends no request.
- It does not create a user. An unmapped user is skipped. The
  [changed users sync](#periodic-sync-and-role-refresh) creates eligible
  users.
- Workflow steps that fire their own events (`join-group`, `leave-group`,
  `grant-role`, `revoke-role`, `delete-user`) are handled by those events.
  Every other step on a user, including a custom step, can send it.
- The role events of an admin or account change (for example the
  default role of a new user) merge with that change. The user is sent
  once.
- On an older version, the plugin logs one line at startup for each event
  type it cannot use. Those changes wait for the next sync.

**User deletes from any source.** The listener catches Keycloak's
internal user-removal events. So it sends every user delete that fires
one: the admin API, account self-deletion, a workflow delete step,
partial import, removal of a managed organization member, and Keycloak's
removal of an LDAP user whose entry is gone (when *Remove invalid users*
is on, the default). Keycloak fires one of two events, depending on the
path, and sometimes both. The plugin sends each delete once.

- The delete goes into the outbox, in the delete's transaction.
- This works on all supported Keycloak versions.
- An LDAP sync that removes users fires no event. The
  [LDAP-deletion reconciler](ldap-federation-support.md) covers these.
- A realm delete fires no user events. Its users are not deleted on the
  SCIM server.

**Brokered logins.** At each login through an identity provider, the
identity provider's data can change the user without an event. Examples:
the identity provider's sync mode `FORCE`, or an attribute mapper in
`FORCE` mode. So the listener records the user at each `LOGIN` event that
names an identity provider. After the commit, the plugin compares the
user's SCIM body with a hash of the last body it sent. It sends the user
only when the body changed, so most logins send nothing. This works on
all supported Keycloak versions.

- The plugin does not create a user at login. An unmapped, deactivated,
  or excluded user is skipped.
- The first login of a new user does not send the user a second time.
- The hash is not stored when a user is created, and an admin or account
  change clears it. So the next brokered login after one of these sends
  the user once and stores the hash.
- A failure is logged as a warning and not retried. The next login sends
  the user again, because the hash did not change.

User propagation does not depend on email verification. A user create
or update propagates to SCIM whether or not the email is confirmed.
Earlier versions gated the event path on `isEmailVerified()`. That made
event propagation inconsistent with sync, and could miss users whose
verification state was not yet visible when the event fired. To
restrict *which* users propagate, use the `users-required-role` component
setting. It applies the same way on both the event and sync paths.

## Reconcile endpoint

The plugin adds routes to Keycloak's admin API, under
`/admin/realms/{realm}/scim`.

| Method | Path | Query | Description |
| --- | --- | --- | --- |
| `POST` | `/admin/realms/{realm}/scim/components/{componentId}/reconcile` | `staleThresholdSeconds`, `dryRun`, `force` (all optional) | Runs one reconcile pass for the SCIM provider component with this ID. Use it after a known LDAP cleanup, so you do not wait for the timer. |
| `GET` | `/admin/realms/{realm}/scim/components/{componentId}/status` | none | Returns the status of the SCIM provider component. See [Status endpoint](#status-endpoint). |
| `POST` | `/admin/realms/{realm}/scim/components/{componentId}/test-connection` | none | Sends one request to the server's `/ServiceProviderConfig`, and says what failed. See [Test the connection](#test-the-connection). |
| `POST` | `/admin/realms/{realm}/scim/components/{componentId}/users/{userId}/send` | none | Sends one user to the server now, and returns its mapping. See [Send one user or group now](#send-one-user-or-group-now). |
| `POST` | `/admin/realms/{realm}/scim/components/{componentId}/groups/{groupId}/send` | none | Sends one group to the server now, and returns its mapping. |
| `POST` | `/admin/realms/{realm}/scim/users/{userId}/send` | none | Sends one user to each SCIM component of the realm now. |
| `POST` | `/admin/realms/{realm}/scim/groups/{groupId}/send` | none | Sends one group to each SCIM component of the realm now. |
| `POST` | `/admin/realms/{realm}/scim/components/{componentId}/drift` | none | Lists the server's users and groups, and compares them with the mappings. Sends no write. With `repair=true`, starts a repair in the background and answers `202`. See [Detect drift](#detect-drift). |

Without `staleThresholdSeconds`, the pass uses the component's
`ldap-reconciler-stale-threshold-seconds`, the same value as the timed
pass. With it, the parameter replaces the setting for this one pass. A
value below 1 gives `400`.

A `200` response has this body:

```json
{"usersRemoved": 3, "usersRemoval": "deactivate", "groupsRemoved": 1,
 "staleThresholdSeconds": 172800}
```

- `usersRemoved`: users that the pass deleted or deactivated on the SCIM
  server.
- `usersRemoval`: the component's `users-removal` value, `delete` or
  `deactivate`.
- `groupsRemoved`: federated groups with no local members that the pass
  deleted on the SCIM server.
- `staleThresholdSeconds`: the threshold that the pass used.

An error from the plugin has the body `{"error": "..."}`. A component
ID that is not a SCIM provider component gives `404`.

### The guard against mass removal

A broken LDAP connection or a bad LDAP search can make many users look
gone. Then one pass could remove most users from the SCIM server. The
guard stops this.

Before a pass sends a removal, it counts the users and the groups that
it would remove. It compares each count with the number of mapped users
or groups that it checked. If a count is more than 10, and more than
`ldap-reconciler-max-removal-percent` percent of the checked number,
the pass removes nothing:

- The timed pass logs an `ERROR` line that starts with
  `Reconciler <componentId> removed nothing:`, and gives the counts.
- The endpoint logs the same line and returns `409`, with the counts in
  the `error` text.

The guard always allows 10 removals or fewer, so a small realm can
still lose a few users.

When the removals are right, for example after a planned LDAP cleanup,
call the endpoint with `force=true`. The pass then ignores the guard
and logs a `WARN` line. Before you do this, use `dryRun=true` to see
the list.

### Dry run

With `dryRun=true`, the endpoint finds what a pass would remove, and
removes nothing. A `200` response has this body:

```json
{"dryRun": true, "usersRemoval": "deactivate",
 "usersToRemoveCount": 2,
 "users": [{"id": "4c1f...", "name": "alice"}, {"id": "9a2e...", "name": null}],
 "usersChecked": 40,
 "groupsToRemoveCount": 1, "groups": [{"id": "d7b0...", "name": "old-team"}],
 "groupsChecked": 5,
 "staleThresholdSeconds": 172800, "maxRemovalPercent": 10}
```

- `usersToRemoveCount` and `groupsToRemoveCount`: how many users and
  groups the pass would remove.
- `users` and `groups`: the first 100 of them, with the Keycloak ID and
  the username or group name. `name` is `null` when the Keycloak user
  or group is gone.
- `usersChecked` and `groupsChecked`: the mapped users and groups that
  the pass checked.
- `maxRemovalPercent`: the component's
  `ldap-reconciler-max-removal-percent`.
- `guard`: the reason that a pass without `force=true` would remove
  nothing. The field is left out when the guard allows the pass.

`dryRun=true` ignores `force`.

### Status endpoint

`GET /admin/realms/{realm}/scim/components/{componentId}/status` returns
the status of one SCIM provider component. It sends no SCIM request.
The caller needs an admin API token that may view the realm's users.

```json
{"componentId": "8f3c...",
 "lease": {"holder": "1b2d...", "acquiredAt": "2026-01-01T10:00:00Z",
           "renewedAt": "2026-01-01T10:04:30Z", "heldSeconds": 285,
           "stale": false},
 "lastSync": {"at": "2026-01-01T09:00:12Z",
              "result": "0 imported users, 120 updated users, 0 removed users, 0 users failed sync"},
 "lastReconcile": {"at": "2026-01-01T03:00:05Z",
                   "result": "timed pass removed 2 users (deactivate) and 0 groups"},
 "lastDriftCheck": {"at": "2026-01-01T04:00:20Z",
                    "result": "users: 0 unmapped, 1 gone; groups: 0 unmapped, 0 gone, 0 with other members"},
 "lastRoleRefresh": {"at": "2026-01-01T09:30:41Z",
                     "result": "finished: 0 imported users, 120 updated users, 0 removed users, 0 users failed sync"},
 "outbox": {"ready": 0, "failed": 0, "holder": "kc-0-4f1a..."},
 "serviceProviderConfig": {"bulk.tried": true, "bulk.maxOperations": 1000,
            "bulk.maxPayloadSize": 1048576, "patch.supported": true,
            "filter.supported": true, "filter.maxResults": 200,
            "etag.supported": false, "readAt": "2026-01-01T09:30:00Z"},
 "node": {"roleRefresh": "SCHEDULED"}}
```

Keycloak leaves out a field that has no value. The database holds
these parts, so each node gives the same answer:

- `lease`: the sync run or role refresh that holds the component's
  lease. It is left out when none does. `stale: true` means that the holder
  stopped renewing the lease, so the next run takes it.
- `lastSync`: the end time and the result of the last sync run. A sync that another run refused is not stored.
- `lastReconcile`: the end time and the result of the last reconcile
  pass, timed or from the endpoint. A refused pass is stored
  with its reason. A dry run is not stored.
- `lastDriftCheck`: the end time and the counts of the last drift
  check, timed or from the endpoint. A failed check shows
  `failed: <reason>`. After a repair, it shows the repair result, which
  starts with `repair done.`, `repair refused:`, or `repair failed:`.
  See [Detect drift](#detect-drift).
- `lastRoleRefresh`: the end time and the result of the last role
  refresh, from any node. The result starts with `finished:` when the
  refresh visited every user, or `stopped:` when it stopped early, for
  example at a node stop. A refresh that another run refused is not
  stored.
- `outbox`: the [outbox](#the-outbox) rows of the component. `ready`
  counts the rows that wait to be sent, also the rows that wait for
  their backoff. `failed` counts the rows that the sender no longer
  sends; see [Failed outbox rows](#failed-outbox-rows).
  `oldestAgeSeconds` is the age of the oldest ready row, and is left
  out when there is none. `holder` is the node that sends the rows, and
  is left out when no node holds a lease that is not stale.
- `serviceProviderConfig`: the fields of the newest read of the
  server's `/ServiceProviderConfig` by any node, and its time in
  `readAt`. It is left out until a node reads the document. A failed
  read is not stored. A field that the document did not give is left
  out. `bulk.tried` is `true` unless the document says
  `bulk.supported=false`, or `/Bulk` answered `404`, `405` or `501`.
  Each node keeps its own read for one hour, so a node can use older
  fields than the status shows until its read ends.
  See [The server's /ServiceProviderConfig](#the-servers-serviceproviderconfig).

The `node` part is the memory of the node that answers:

- `roleRefresh`: the role refresh state of this component on this node:
  `SCHEDULED`, `RUNNING` or `RUNNING_AGAIN`. It is left out when idle.

A component ID that is not a SCIM provider component gives `404`.

3.0 removed `node.pendingAsyncWork` and `node.pendingComponentWork`. Use
`outbox.ready` instead.

### Failed outbox rows

After 10 failed sends, the rows of a resource are `failed`, and the
sender no longer sends them. After a transient failure, this takes 298
failed sends, about one day. Two routes show them and send them again.
A component ID that is not a SCIM provider component gives `404`.

`GET /admin/realms/{realm}/scim/components/{componentId}/outbox/failed?first=0&max=100`
lists the failed rows, oldest first. It sends no SCIM request. The
caller needs a token that may view the realm's users. `max` is 1 to
1000, and 100 when it is not given.

```json
[{"id": 4711, "type": "User", "resourceId": "5e0a...", "op": "create",
  "attempts": 10, "lastError": "InvalidResponseFromScimEndpointException: ...",
  "createdAt": "2027-01-01T10:00:00Z"}]
```

- `type` is `User`, `Group`, `Members` (the membership changes of the
  group `resourceId`; `memberId` is the user), or `LdapGroups` (the
  groups of the LDAP user `resourceId`).
- `lastError` is the error of the last send, cut to 1000 characters.

`POST /admin/realms/{realm}/scim/components/{componentId}/outbox/retry`
sets all failed rows of the component back to ready, with a new count
of tries. With `?type=User&resourceId=...`, it sets only the rows of
that resource. Give both or neither. The caller needs a token that may
manage the realm's users. The answer is `{"retried": 3}`, and the
sender looks for the rows at once.

Fix the cause first, for example the server's answer in `lastError`.
Else the rows fail again after 10 more sends.

### Test the connection

`POST /admin/realms/{realm}/scim/components/{componentId}/test-connection`
sends `GET /ServiceProviderConfig` to the SCIM server, with the
component's auth. For a component that sends users, it then sends
`GET /Users?startIndex=1&count=1`, so a credential that may read the
document but not the users fails the test. It has no retry, and it
changes nothing. The caller needs an admin API token that may manage
the realm's users, because the requests send the component's
credentials.

The answer is `200` also when the test fails. The body says what
failed:

```json
{"ok": false, "endpoint": "https://scim.example.test/scim/v2",
 "problem": "auth", "status": 401, "millis": 84,
 "detail": "The server refused the credentials (HTTP 401). Check the auth method and its secret. The server said: {\"detail\":\"bad token\"}"}
```

`problem` is one of:

| Value | What failed |
| --- | --- |
| `config` | The plugin cannot build the request, for example a vault reference with no value. |
| `url` | The host name does not resolve, or the server answers `404`. |
| `connect` | No connection: a wrong host or port, a firewall, or all request slots on the node are busy. |
| `tls` | The TLS handshake: an untrusted or expired certificate, or a wrong host name. |
| `timeout` | The server did not answer within the read timeout. |
| `auth` | The server answers `401` or `403`, or the OAuth token request fails. |
| `server` | The server answers another error status. |
| `content` | The answer is not JSON, for example a login page, or it is not a `ServiceProviderConfig` document. |

When `ok` is `true`, `serviceProviderConfig` has the fields that the
plugin reads from the document, after the node option
`service-provider-config-ignore`. The test does not change the node's
cached copy. `checked` lists the requests that the test sent.

#### Test settings before you save them

A body replaces saved settings for this one test:

```json
{"config": {"endpoint": "https://new-scim.example.test/scim/v2",
            "auth-bearer-token": "the-new-token"}}
```

- A value can be a string, or a one-item list, as the admin API writes
  a component config. `null` removes the setting for the test.
- The value `**********`, the admin API's mask for a secret, keeps the
  saved secret.
- If the body changes `endpoint`, `auth-oauth-token-url` or
  `auth-oauth-issuer-url`, it must give each saved secret again. Else
  the answer is `400`. A saved secret never goes to a URL that the
  saved settings do not name.
- A test with a body needs `manage-realm`, as a save does.
- `overridden` lists the keys that the body replaced. The test uses its
  own token cache entry, and drops it at the end.

A component ID that is not a SCIM provider component gives `404`.

#### Test from the admin console

The admin console cannot show a button for a plugin. Use the check box
"Connection: test on save" (`test-connection-on-save`), the last field
of the SCIM form:

1. Change the settings, if you want to.
2. Turn on "Connection: test on save".
3. Click Save.

The save first runs the same test as the route, with the settings in
the form. The settings do not need to be saved yet.

- A failed test stops the save. The console shows the message, for
  example `Connection test failed (auth): The server refused the
  credentials (HTTP 401). ...`. The value in parentheses is `problem`
  from the table above. Nothing is stored.
- A good test saves the settings. The console shows its usual "saved"
  alert. It does not show the fields of the server's
  `/ServiceProviderConfig`. Use the route to see them.
- The plugin never stores the key. The box stays on in the form after
  a save, so the next save tests again. A reload shows it off.
- The save waits for the test. A server that does not answer holds the
  save for up to the interactive timeouts and their retries.
- A realm export never has the key. A realm import or an admin API
  call tests only when it sends `test-connection-on-save` as `true`.
- The test sends the secrets of the save to the URL of the save, also a
  saved secret to a new URL. The route asks for the secret again in
  this case. A save gives no new risk: the next sync sends the same
  secret to the same URL.

### Send one user or group now

`POST .../components/{componentId}/users/{userId}/send` and
`POST .../components/{componentId}/groups/{groupId}/send` send one
Keycloak user or group to the component's SCIM server at once. Use them
to debug one resource. The caller needs an admin API token that may
manage the realm's users.

- Without a mapping, the route sends a create. A `409` can adopt the
  server's resource, as for any create. See
  [When a create gets 409](#when-a-create-gets-409).
- With a mapping, the route sends a replace, whatever the body hash
  says. Then it clears the body hash, as an admin change does.
- A resource that the component's filters exclude is not sent.

The answer has the mapping after the send:

```json
{"type": "User", "id": "6e1a...", "sent": true, "action": "replace",
 "remoteId": "2c94...", "deactivated": false}
```

- `action`: `create`, `replace`, or `none` when the filters exclude the
  resource. Then `detail` says why.
- `remoteId`: the server's id of the resource. It is left out without a
  mapping.
- `bodyHash`: the stored body hash. It is left out after a replace,
  because the route clears it.
- `deactivated`: `true` when the mapping is flagged as deactivated on
  the server.

A failed send gives `502` with the same body. `sent` is `false`, and
`detail` has the server's answer. An unknown user or group gives `404`.
A component that does not send users, or groups, gives `409`.

To send to every SCIM component of the realm at once, use
`POST .../scim/users/{userId}/send` or `POST .../scim/groups/{groupId}/send`.
The answer has one entry for each component:

```json
{"type": "User", "id": "6e1a...", "components": [
  {"componentId": "8f3c...", "componentName": "scim-a",
   "send": {"type": "User", "id": "6e1a...", "sent": true, "action": "create", "remoteId": "2c94...", "deactivated": false}},
  {"componentId": "91d0...", "componentName": "scim-b",
   "skipped": "the component does not send users"}]}
```

A component that is disabled, or that does not send the type, has a
`skipped` reason and no `send`. If a send fails on any component, the
answer is `502`, and the body still has every result. A realm with no
SCIM component gives `404`.

### Detect drift

`POST .../components/{componentId}/drift` pages through the server's
`/Users` and `/Groups`, for the types that the component sends, and
compares them with the component's mappings. It sends no write and
changes no mapping. The caller needs an admin API token that may manage
the realm's users.

```json
{"complete": true, "sorted": true, "millis": 1840,
 "users": {"onServer": 1200, "mappings": 1201,
           "unmapped": 1, "unmappedListed": [{"keycloakId": "6e1a...", "serverId": "77b0..."}],
           "gone": 2, "goneListed": [{"keycloakId": "a3f9...", "serverId": "c1d2..."}]},
 "groups": {"onServer": 40, "mappings": 40, "unmapped": 0, "unmappedListed": [],
            "gone": 0, "goneListed": [], "membersDiffer": 1,
            "membersDifferListed": [{"keycloakId": "0b7e...", "serverId": "5f21..."}]},
 "notes": []}
```

For each type:

- `unmapped`: server resources whose `externalId` is the ID of a
  Keycloak user or group, but which have no mapping. A sync with
  `sync-import` adopts them, or a create gets `409`.
- `gone`: mappings whose server resource the server did not list. The
  next replace re-creates the resource.
- `membersDiffer` (groups only): mapped groups whose server members are
  not the mapped Keycloak members. If the server's group list has no
  `members` attribute, the check reads each mapped group by id, one
  request each, and a note says how many.

Each `...Listed` array has at most 100 items. The counts are always
whole. A check that finishes sets the `keycloak_scim_drift_resources`
gauge on the node.

Without `sort.supported` in the server's `/ServiceProviderConfig`, a
resource that is added or removed during the check can move a page.
Then `sorted` is `false`, and a note says to run the check again.

When the server sorts its lists, the check reads the server's list and
the mappings side by side, one page of each at a time. Its memory then
holds about one page of each, and the members of one group. Both sides
must come in the same order. When they do not, for example because the
database sorts upper and lower case in a different way, the check
starts again with all ids in memory, and a note says so.

Without `sort.supported`, the check first reads all of the server's
list. It keeps at most 50,000 ids (resource ids and member ids) in
memory, and writes each full run to a file in the Java temporary
directory (`java.io.tmpdir`), sorted. Then it reads the files together
in id order, and compares them with the mappings as above. A resource
that two pages both list counts once. The files need about 100 bytes
for each id, and the check deletes them at its end.

The check runs inside the admin request. On a large server, it can
take minutes. A failed list
request gives `502`, with `complete: false` and the `error`.

#### Run the check in the background

Set `drift-check-interval-seconds` to run the check at an interval.
`0`, the default, turns the timed check off. The lowest interval is
`300` (5 minutes), because each check lists the whole server.

- One node at a time runs the check of a component. A Keycloak cluster
  lock for each component makes sure of this. A repair takes the same
  lock.
- The timed check changes nothing on the server. To repair, call the
  endpoint with `repair=true`.
- The result goes to `lastDriftCheck` in the
  [status endpoint](#status-endpoint), and to a log line at INFO.
- The `keycloak_scim_drift_resources` gauge is set only on the node
  that ran the check. Read it as the maximum over the nodes.
- A save of the component reschedules the check at once on the node
  that handled the save. Each other node reschedules it within one
  minute: each node checks the SCIM components once a minute, and
  schedules again a component whose schedule settings changed. This is
  also true for the LDAP reconciler. The node that runs the check reads
  the component again, so a check that is turned off does not run.

#### Repair drift

`POST .../components/{componentId}/drift?repair=true` starts the check
and the repair in the background on the node that gets the request. It
answers `202` at once, with `{"status": "started"}`. If a check or a
repair of the component runs already, on any node, it answers `409` and
starts nothing. The repair repairs what the check found:

- `unmapped`: the plugin writes the mapping to the server resource, as
  a create that gets `409` adopts it. It leaves the resource if the
  component's filters exclude it. When the Keycloak resource is mapped
  already:
  - If its mapped server resource is gone, the mapping moves to the
    unmapped one (`moved`). The gone one is not created again.
  - Else the server has a duplicate. The plugin leaves it, unless the
    request has `duplicates=delete`. Then the plugin deletes the
    unmapped duplicate on the server (`duplicatesDeleted`), and keeps
    the mapping that it has. The delete ignores `users-removal`: a
    deactivated duplicate would stay unmapped.
- `gone`: the plugin writes a replace to the outbox. The outbox sends
  it, the server answers `404`, and the plugin re-creates the resource. A mapping whose Keycloak resource is
  gone, or which is flagged as deactivated, is dropped instead, so
  nothing that was removed comes back. This part runs only when the
  server sorts its lists (`sort.supported`), because an unsorted page
  can make a resource look gone.
- `membersDiffer`: the plugin writes a replace of the group to the
  outbox. The outbox sends the group again, with all its members.

The mapping changes and the outbox rows commit together, at the end of
the repair. The duplicate deletes are sent by the repair itself, because
they have no outbox key.

The result goes to `lastDriftCheck` in the
[status endpoint](#status-endpoint), and to a log line. It has the check
counts from before the repair, and for each type the counts: adopted,
moved, duplicates deleted, re-creates queued, dropped, group sends
queued, skipped and failed. It names the first skipped or failed item.
The log has a WARN line for each skipped or failed item, with the
reason. A failed send of a queued row shows in the `outbox` part of the
status, as for each outbox row.

The repair holds the lock for at most one hour. If the node stops during
the repair, the next repair can start after one hour.

The repair has the same guard as the reconcile: if more than 10 users,
or groups, are gone, and more than
`ldap-reconciler-max-removal-percent` percent of the mappings, the
repair changes nothing. The result starts with `repair refused:`. A broken server list can make
most resources look gone. With `duplicates=delete`, the guard counts
the duplicates to delete in the same way. `force=true` skips the
guard. Another value of `duplicates` gives `400`.

### The old route

Before 2.0, the route was `POST /realms/{realm}/scim-reconcile/{componentId}`,
with the query parameter `thresholdHours`. In 2.x, each request to
`/realms/{realm}/scim-reconcile/...` gets `410 Gone`, with a JSON body
that names the new route. Release 3.0 removes the old route.

The old `GET .../metrics` and `POST .../metrics/reset` routes are gone
too. Use [Metrics](#metrics) instead.

### Caller authentication

Keycloak authenticates the caller, as for every admin API route. The
caller sends an `Authorization: Bearer <access token>` header. The route
then requires `manage-users` on the realm in the path. This is the rule
of Keycloak's own user routes, so:

- An admin of the `master` realm can call the route for each realm that
  it manages.
- An account in the realm itself needs `manage-users` on the
  `realm-management` client. `realm-admin` includes it.
- Fine-grained admin permissions apply.

Responses:

- `401`, when the `Authorization` header is missing, or the token does
  not verify.
- `403`, when the caller cannot manage the realm's users.

A typical operator setup uses a confidential client in the target
realm, with service accounts enabled, and grants its service-account
user `realm-management` `manage-users`. Fetch a token from that realm's
token endpoint with the `client_credentials` grant.

Keycloak 26.8.2 and later accept an admin API token only if it has the
`kc-admin-api` scope. Keycloak's own admin clients have it. For your
own client, add the `kc-admin-api` client scope to the client as a
default scope. Older versions do not have this scope and do not need
it.

## Metrics

The plugin registers its meters with Micrometer, which Keycloak ships.
Start Keycloak with `metrics-enabled=true` to see them on `/metrics` on
the management port (9000 by default). With metrics off, the meters
cost almost nothing and show nowhere.

| Prometheus series | Type | Tags | Meaning |
| --- | --- | --- | --- |
| `keycloak_scim_requests_seconds_count`, `_sum`, `_max` | Timer | `realm`, `component`, `resource`, `operation`, `outcome` | SCIM operations sent to the SCIM server. One sample covers one operation, with its retries and its token refresh. |
| `keycloak_scim_async_pending` | Gauge | none | Async SCIM work that is queued or running: the role refreshes that run on this node, and, for the whole cluster, the outbox rows whose time has come. A role refresh that waits for its delay does not count, and neither does an outbox row that waits for its next try. |
| `keycloak_scim_outbox_rows` | Gauge | `state` (`ready` or `failed`) | The [outbox](#the-outbox) rows of all components, from the database, so each node gives the same value. A `failed` row needs an admin: see [Failed outbox rows](#failed-outbox-rows). The value can be up to 5 s old. |
| `keycloak_scim_outbox_oldest_age_seconds` | Gauge | none | The age of the oldest ready outbox row, or 0 when there is none. A value that keeps rising means that the SCIM server does not take the changes. The value can be up to 5 s old. |
| `keycloak_scim_drift_resources` | Gauge | `realm`, `component`, `resource`, `kind` | What the last complete drift check on this node found. `kind` is `unmapped`, `gone`, or `members_differ`. See [Detect drift](#detect-drift). |
| `keycloak_scim_conflicts_total` | Counter | `realm`, `component`, `resource` | PUTs and PATCHes that got `412`, because the resource changed on the SCIM server. Only with `if-match=true`, the default. See [Changes made on the server](#changes-made-on-the-server). |
| `keycloak_scim_bulk_operations_total` | Counter | `realm`, `component`, `resource`, `operation`, `outcome` | Operations in the `/Bulk` responses of the SCIM server, one count for each operation. `operation` is `bulk_create`, `bulk_replace`, `bulk_delete`, or `bulk_deactivate`. The timer above has one sample for the whole request. This counter shows the result of each operation in it. A user that falls back to a single request is not counted here. |

Tag values:

- `operation`: `create`, `replace`, `delete`, `deactivate`,
  `group_member_add`, `group_member_remove`, `group_member_batch` (a coalesced
  PATCH, see `groups-coalesce-seconds`), `bulk_create`, `bulk_replace`,
  `bulk_delete`, `bulk_deactivate`,
  `read` (the read of `/ServiceProviderConfig`), `find` (a user or group
  lookup after a create `409`).
- `resource`: `User`, `Group`, or `ServiceProviderConfig`.
- `outcome`: `success` (2xx), `client_error` (4xx), `server_error`
  (5xx), `transport_error` (no response, for example a timeout). On
  `keycloak_scim_bulk_operations_total`, `missing` means that the
  response had no operation for that user.
- `realm`: the realm name.
- `component`: the SCIM provider component ID.

User IDs, group IDs, URLs, and status codes are never tags. So the
number of series stays bounded.

Each node has its own meters. Prometheus scrapes each node, and a query
sums over the nodes.

Examples:

```promql
# SCIM errors per second, per component
sum by (component) (rate(keycloak_scim_requests_seconds_count{outcome!="success"}[5m]))

# Mean time of a user create
rate(keycloak_scim_requests_seconds_sum{operation="create"}[5m])
  / rate(keycloak_scim_requests_seconds_count{operation="create"}[5m])

# Failed operations inside /Bulk requests, per component
sum by (component) (rate(keycloak_scim_bulk_operations_total{outcome!="success"}[5m]))
```

## User attributes the plugin uses

| Attribute | Set by | Read by | Purpose |
| --- | --- | --- | --- |
| `scim-skip` | operator (manual) | `UserAdapter.apply`, `GroupAdapter.apply` | Set this to `"true"` on a user or group to opt it out of SCIM propagation. The mapper still fires for it, but propagation stops there. Useful for service accounts, internal admin users, or to exclude one member of a `users-required-role`-eligible group. |
| `ldap-federation-last-seen` | `ScimLdapStorageMapper.onImportUserFromLDAP` | `StaleAttributeWitness` (the reconciler) | ISO-8601 timestamp of the last time Keycloak's LDAP federation observed this user. The reconciler treats a user as absent when this attribute is older than `ldap-reconciler-stale-threshold-seconds`, and propagates deprovisioning (SCIM DELETE, or deactivation under `users-removal=deactivate`). |

## Node settings

These settings apply to one Keycloak node, for all realms and all SCIM
components. They are options of the Keycloak SPI `events-listener`,
provider `scim`. Keycloak reads them at startup. A change needs a
restart, not a rebuild (`kc.sh build`).

| Option | Default | What it does |
| --- | --- | --- |
| `dispatch-threads` | `8` | Worker threads of the outbox sender. The reconciler's parallel deletes have their own pool of the same size, which starts at its first use. More threads send more requests in parallel, and open more connections. Most SCIM servers accept 8 to 16. |
| `http-max-concurrent` | `32` | The most SCIM requests open at once on Keycloak's HTTP client, for all components on this node. A request that waits longer than its pool-lease timeout for a slot fails as a temporary fault and is retried. This limits Keycloak's shared HTTP pool and the memory for response bodies. Keycloak's `spi-connections-http-client-default-*` options set the connection pool, the proxy, the truststore, and the hostname check for these requests. |
| `role-refresh-delay-seconds` | `60` | Seconds between a role change and the role refresh it requests. Changes within this time make one refresh. See [Periodic sync and role refresh](#periodic-sync-and-role-refresh). |
| `service-provider-config-ignore` | empty | A comma-separated list of `/ServiceProviderConfig` fields that the plugin ignores on this node, for a server whose document is wrong. Fields: `bulk.supported`, `bulk.maxOperations`, `bulk.maxPayloadSize`, `patch.supported`, `filter.supported`, `filter.maxResults`, `etag.supported`, `sort.supported`. An ignored field counts as absent, so the component settings decide. Any other name stops the start. Example: `KC_SPI_EVENTS_LISTENER_SCIM_SERVICE_PROVIDER_CONFIG_IGNORE=patch.supported`. See [The server's /ServiceProviderConfig](#the-servers-serviceproviderconfig). |

Each value must be a whole number greater than zero. A bad value stops
Keycloak at startup, with one error that names the option and the
value.

3.0 removed the options `dispatch-queue-capacity`,
`dispatch-block-warn-seconds`, `bulk-drain-size`, and
`shutdown-drain-seconds`, with the in-memory queues. A node that still
sets one logs a WARN at startup, and the value has no effect. See
[Upgrading to 3.0](upgrading-to-3.0.md).

Set an option in one of these ways. The examples set `dispatch-threads`
to 16.

| Where | Form |
| --- | --- |
| `conf/keycloak.conf` | `spi-events-listener-scim-dispatch-threads=16` |
| Command line | `kc.sh start --spi-events-listener-scim-dispatch-threads=16` |
| Environment | `KC_SPI_EVENTS_LISTENER_SCIM_DISPATCH_THREADS=16` |

Keycloak 26.3 and later also accept a form with two dashes between the
SPI, the provider, and the option:
`spi-events-listener--scim--dispatch-threads=16` and
`KC_SPI_EVENTS_LISTENER__SCIM__DISPATCH_THREADS=16`. These versions
still accept the form with one dash, with no warning. Keycloak versions
before 26.3 ignore the form with two dashes, with no warning, and the
plugin uses the default. Use the form with one dash if any node runs a
version before 26.3.

At startup, the plugin logs one INFO line with each value and where it
came from: `option` or `default`. Keycloak does not
show these options in its server info, so use this line to check them.

```text
SCIM node settings: dispatch-threads=16 (option), http-max-concurrent=32 (default), ...
```

### Old -D properties

Before 2.0, JVM system properties set these values. 3.0 removed them.
When one is set, the plugin logs a WARN that names it, and the value has
no effect. See [Upgrading to 3.0](upgrading-to-3.0.md#the-old--d-properties-are-removed).

| Removed -D property | Use instead |
| --- | --- |
| `scim.dispatch.threads` | `dispatch-threads` |
| `scim.http.maxConcurrent` | `http-max-concurrent` |
| `scim.roles.refreshDelaySeconds` | `role-refresh-delay-seconds` |
| `scim.dispatch.bulkBatchSize` | the component setting `users-bulk-batch-size` |
| `scim.dispatch.queueCapacity` | none: the option was removed too |
| `scim.dispatch.blockWarnMs` | none: the option was removed too |

## JVM system properties

Test aids and test settings. Leave them unset in production.

| Property | Default | Where used | Description |
| --- | --- | --- | --- |
| `scim.sync.lease.simulateCrash` | `false` | `ScimSync` | Test aid. When `true`, a sync run takes its lease and then behaves as a crashed holder: no heartbeat, no release. Later syncs of that component are refused for 120 seconds, and a run longer than that can overlap the next one. The plugin logs a warning on every sync while it is set. Leave it unset in production. |
| `scim.outbox.maxAttempts` | `10` | `OutboxSender` | Test aid. The failed sends after which outbox rows become `failed`. An integration test sets it low, so that it does not wait minutes for the backoff. The plugin logs a warning at startup while it is set. Leave it unset in production. |
| `scim.sync.lease.simulateCrashAgeSeconds` | `0` | `ScimSync` | Test aid, used only with `scim.sync.lease.simulateCrash`. The crashed run records its last renewal this many seconds in the past, so its lease goes stale sooner. An integration test uses it to avoid a 120-second wait. Leave it unset in production. |
| `keycloak.image` | `quay.io/keycloak/keycloak:26.5.7` | integration and performance tests | Overrides the Keycloak base image. The `integrationTestImage` task builds the test image from it once per run: it adds the plugin JAR and runs the Keycloak build step, so each test container starts with `start --optimized`. The CI matrix uses this to verify both the oldest supported and the latest tested release. Not relevant to production. |
| `it.roles.refreshDelaySeconds` | `86400` (`1` in `performanceTest`) | integration and performance tests | Sets the node option `role-refresh-delay-seconds` on the shared test Keycloak. The long default keeps a role refresh from one test out of later tests. Not relevant to production. |
| `-PitSharedKeycloak` (Gradle) | `true` | `integrationTest` | When `true`, each test fork keeps one Keycloak across test classes, and each class deletes its realms at the end. When `false`, each class runs in a new JVM with its own Keycloak: full isolation, but about 30% slower. The directory server and the SCIM sink start once per class in both modes. Not relevant to production. |
| `-PitForks` (Gradle) | one per two CPU cores, 1 to 6 | `integrationTest` | How many test forks run at once. Each fork runs its own containers. Use `1` when Docker has little CPU or memory, for example Docker Desktop on a laptop. Not relevant to production. |

## What's NOT configurable (by design)

- **Retry policy.** `ScimClient` retries `ProcessingException` and
  `IORuntimeException` (network-level errors), plus 429 and 5xx (but not 501)
  responses. Background calls make up to 10 attempts, with exponential
  backoff that starts at 500 ms and has no cap. This covers the
  reconciler. No person waits for it.
  Every part of a sync, and every outbox send, makes up to 3 attempts
  instead. The outbox tries a failed send again later, with its own
  backoff. Its backoff also starts at 500 ms, but is capped at
  5 s. The smaller budget keeps one failing resource from holding a sync
  transaction open for minutes, and keeps a person from waiting for
  minutes on a failing SCIM server.
  When a retried answer has a `Retry-After` header, in seconds or as
  an HTTP date, the plugin waits that long instead, if it is longer
  than the backoff. The wait is capped at 30 s for background calls,
  and at 5 s for a sync or an admin or account event. Each wait still
  uses one attempt.
  This value is hardcoded. A tunable setting here would invite
  per-deployment drift, without a clear benefit.
- **HTTP timeouts.** Background calls, import, and group refresh use 30 s
  for connect, request, and socket, in `ScimClient.genScimClientConfig`. An
  export page and an admin or account event use shorter timeouts
  instead: 1 s to get a pooled connection, 3 s to connect, and 10 s to
  read.
- **`/Bulk` scope.** SCIM `/Bulk` batching is available only for the
  federation-sync user **create** path (opt-in through the
  `users-bulk-create` component setting, see above) and for the user
  replaces of a SCIM sync (`users-bulk-replace`), and for the user
  removals of the reconciler (`users-bulk-delete`). Event deletes,
  group removals, and group-membership operations still send one HTTP
  request each.
  Extending `/Bulk` to them is a deferred follow-up, pending the
  performance data in `docs/performance.md`.
- **Async dispatch on/off.** The LDAP-import path is always async,
  since the v0.x performance work. The plugin keeps the synchronous
  `ScimDispatcher.run` method for the reconciler endpoint, which needs
  to return a count synchronously.
- **OAuth token-endpoint retry on 5xx.** When `auth-method=oauth-client-credentials`,
  a failed token fetch (a network error, or 5xx from the authorization
  server) surfaces immediately as an error on the calling SCIM
  operation. There is no retry loop for the token request itself.
  This matches the SCIM-server no-retry gap above.
- **OAuth proactive refresh.** Token refresh is lazy. The plugin
  replaces the cached token only when `expires_in − 30s` has elapsed,
  or when it receives a 401/403 from the SCIM server. There is no
  background thread that refreshes ahead of expiry.
