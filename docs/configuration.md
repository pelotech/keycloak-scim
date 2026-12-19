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
4. A **`/realms/{realm}/scim-reconcile/...`** REST endpoint. It takes
   query parameters, not stored settings.
5. **User attributes** that the plugin reads (to let an operator opt a
   user out) and writes (to track when it last saw a user).

The plugin also reads JVM-level **system properties** to tune build and
runtime behaviour.

## SCIM provider component

Add this component through the Admin Console: *User Federation → Add →
scim*. You can also add it through the admin REST API: send
`POST /admin/realms/{realm}/components` with
`providerType=org.keycloak.storage.UserStorageProvider` and
`providerId=scim`. You can edit most settings later. When you do, the
`onUpdate` hook reschedules timers as needed.

### Connection

| Name | Type | Default | Description |
| --- | --- | --- | --- |
| `endpoint` | string | *required* | Base URL of the SCIM 2.0 server. From this base URL, the server must expose `/Users`, `/Groups`, `/ServiceProviderConfig`, `/Schemas`, and `/ResourceTypes`. Example: `https://identity.example.com/scim/v2`. |
| `content-type` | enum | `application/scim+json` | Content-Type header on outbound SCIM requests. Set it to `application/json` only if the SCIM server rejects the standard `application/scim+json`. Options: `application/scim+json`, `application/json`. |

### Authentication

| Name | Type | Default | Description |
| --- | --- | --- | --- |
| `auth-mode` | enum | `NONE` | One of `NONE`, `BASIC_AUTH`, `BEARER`, `CLIENT_CREDENTIALS`. Use `NONE` for local development only. In production, always use `BEARER` or `CLIENT_CREDENTIALS`. |
| `auth-user` | string | — | Username for `BASIC_AUTH`. Ignored for other modes. |
| `auth-pass` | password | — | Password for `BASIC_AUTH`, or a static token for `BEARER`. Keycloak's Vault Provider stores this value encrypted, where configured. Ignored for `CLIENT_CREDENTIALS`. |
| `oauth-client-id` | string | — | OAuth client ID for the `CLIENT_CREDENTIALS` grant. Required when `auth-mode=CLIENT_CREDENTIALS`. Ignored for other modes. |
| `oauth-client-secret` | password | — | OAuth client secret for the `CLIENT_CREDENTIALS` grant. Required when `auth-mode=CLIENT_CREDENTIALS`. Keycloak's Vault Provider stores this value encrypted, where configured. Ignored for other modes. |
| `oauth-token-endpoint` | string | — | Full URL of the OAuth 2.0 token endpoint. Required when `auth-mode=CLIENT_CREDENTIALS`. It must be an absolute `http` or `https` URL with a host, for example `https://keycloak.example.com/realms/main/protocol/openid-connect/token`. The plugin checks this value when you save the component. Ignored for other modes. |
| `oauth-scope` | string | — | Space-separated OAuth scopes to request. Optional. When set, the plugin sends it as the `scope` parameter on the token request. When blank, it omits the parameter. Ignored for modes other than `CLIENT_CREDENTIALS`. |

### Propagation toggles

| Name | Type | Default | Description |
| --- | --- | --- | --- |
| `propagation-user` | bool | `true` | When false, user create, update, and delete events do not trigger SCIM calls. Use this for groups-only deployments, or to pause user propagation during maintenance. |
| `user-provision-on-update` | bool | `false` | Allow eligible interactive updates with no local mapping to attempt `POST /Users`, including disabled users with `active: false`. Off or absent, a missing mapping raises `InconsistentScimMappingException`. Check for existing remote accounts before enabling. See [recovery scenarios](missing-user-mappings.md#which-operations-can-provision-a-user). |
| `propagation-group` | bool | `true` | The same toggle, for group create, update, and delete events, and for group-membership changes. |
| `bulk-enabled` | bool | `false` | When true, the plugin combines federation-sync user **create** operations into SCIM `/Bulk` requests, instead of sending one `POST /Users` per user. The SCIM server must support `/Bulk`. Set `scim.dispatch.bulkBatchSize` to at most the server's advertised `maxOperations`. Only the LDAP-import create path is batched. Replace, delete, and membership operations still go one at a time. Bulk mode helps most against a slow or high-latency SCIM server. Against a fast local server it can be slightly slower than sending one request at a time (see `docs/performance.md`). This is why the default is off. |

`propagation-user` and `propagation-group` apply independently per
destination to admin events, LDAP imports and SCIM sync. The recovery
setting requires user propagation. It does not enable recovery during LDAP
re-imports or change which users SCIM refresh provisions.

Even with recovery off, review the [upgrade impact](missing-user-mappings.md#upgrade-impact-even-with-recovery-off)
for create response IDs, duplicate mappings, membership ordering and
admin rollback enforcement.

### Replication filtering

| Name | Type | Default | Description |
| --- | --- | --- | --- |
| `group-filter` | string | — | Optional Java regular expression (full match). When set, only groups whose display name matches are propagated to SCIM. Leave empty (default) to propagate all groups. See [Group name filter](#group-name-filter) below. |
| `group-subgroup-of` | string | — | Optional group display name or absolute path (e.g. `/customers/customer1`). Values starting with `/` match the exact full path; other values match the exact display name of any ancestor. Only direct or indirect descendants are propagated, not the container itself. Leave empty (default) to propagate all groups regardless of hierarchy position. Can be combined with `group-filter`. See [Sub-group-of filter](#sub-group-of-filter) below. **Note:** when using filtered replication of groups, the current implementation has some caveats worth noting: when a new sub group is created in the Admin console after the filter has been configured, a manual sync-refresh should be triggered to also sync the new sub-group to the target system. Additionally, when moving an existing subgroup into a new parent container also a sync-refresh should be triggered |

### Deprovisioning mode

| Name | Type | Default | Description |
| --- | --- | --- | --- |
| `delete-mode` | enum | `deactivate` | How user deprovisioning reaches the SCIM server. Options: `deactivate`, `delete`. Values are case-sensitive. The admin console and the admin REST API reject any other value. A realm import does not check the value. The plugin reads any value other than `delete` as `deactivate`, and logs a warning once for each component. |

With `deactivate` (the default), the plugin never hard-deletes users.
A deactivated user can come back under the same remote id. A deleted
user cannot, so only an exact `delete` deletes. Every deprovisioning
path (any user delete that the [scim event listener](#scim-event-listener)
sees, and the LDAP-deletion reconciler) instead marks the remote user inactive and keeps the local
mapping.

With `delete`, the plugin sends `DELETE /Users/{id}` and drops the local
mapping. This was the default in version 1.8.0 and earlier.

By default (`user-patchOp=false`), deactivation sends a `GET /Users/{id}`,
then a `PUT /Users/{id}` of the fetched resource with `active: false`. If
the GET already shows the user as inactive, the plugin sends no PUT. With
`user-patchOp=true`, it sends a single `PATCH` that replaces `active`. A
404 on any call means the resource is already gone from the SCIM server,
so the plugin treats the deprovision as complete.

The GET-then-PUT path sends back only what the GET returned. If your SCIM
server leaves stored attributes out of its GET response, the PUT can
clear them. Such a server should use `user-patchOp=true`, so that
deactivation changes only `active`.

The plugin records each deactivation locally, in the `DEACTIVATED_AT`
column on the mapping row. Because of this record:

- The reconciler skips already-deactivated users on later passes. It
  sends no repeated writes and no per-pass HTTP calls for retained users.
- `sync-refresh` also skips deactivated mappings. A local copy that still
  exists is not proof that the user is back.
- `sync-import` neither deletes nor re-imports inactive, unmatched remote
  users while this mode is active.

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
not affected. It already propagates as an ordinary update with
`active: false`.

### Failure handling on interactive events

By default, the plugin is fail-open. When a SCIM call fails, the Keycloak
change still commits, and the plugin logs the failure. Some deployments
treat the SCIM server as authoritative: a Keycloak change should not stand
if the plugin cannot mirror it there. For these, `rollback-strategy` lets
an interactive event roll the Keycloak transaction back instead.

| Name | Type | Default | Description |
| --- | --- | --- | --- |
| `rollback-strategy` | enum | `never` | For classified failures on interactive events, `never` logs the failure without requesting rollback. `always` requests rollback for every classified failure. `critical-only` requests rollback for transient failures such as transport errors, HTTP 429 or 5xx and recognized temporary database errors during recovery. See the [rollback table](missing-user-mappings.md#interactive-rollback). |

A missing mapping on a user update with recovery disabled is a classified
failure. Duplicate rows and database lookup faults outside eligible recovery
are logged without a plugin rollback request. The database can still require
rollback. See [mapping lookup outcomes](missing-user-mappings.md#mapping-integrity-and-lookup-failures).

This setting applies to synchronous, pre-commit events handled by the
`scim` listener, including admin user updates, membership changes and
account edits. The listener runs in the Keycloak operation's transaction.
When policy requires rollback, the plugin marks
that transaction rollback-only and registers a prepare-phase veto. The veto
also prevents endpoints that explicitly call commit from persisting the
change. This fixes an earlier gap where the rollback-only flag alone
could leave an admin edit committed despite the configured policy.

LDAP import workers send SCIM requests after the import commits, so
`rollback-strategy` cannot undo that import. Batch sync follows
`sync-on-error` below.

Keycloak rejects a component that sets `rollback-strategy` to anything
other than `never` together with `bulk-enabled=true`, at save time. Bulk
creates run after commit, so they cannot take part in a rollback. Use a
non-bulk component instead.

Know these three things before you enable it:

- **Orphans with more than one SCIM server.** Rollback assumes one
  critical SCIM server. If a realm has several SCIM components and an
  event fans out to more than one, the listener sends to each in turn. If
  one call succeeds and a later one fails and rolls back, the Keycloak
  operation is undone. But the plugin cannot recall the write already sent
  to the first server, and that server's local mapping rolls back with the
  transaction. This leaves an orphan: a SCIM resource with no Keycloak
  mapping, that nothing cleans up. Point `rollback-strategy` at a
  single-server deployment only.
- **Admin REST responses depend on the endpoint.** Admin user updates
  explicitly commit before returning. If SCIM policy vetoes that commit,
  Keycloak returns HTTP 400 and the profile edit is rolled back. User-create
  responses have a different lifecycle: Keycloak builds the `201 Created`
  response before commit. A rolled-back admin user-create can still return
  201 with a `Location` header, even though the user does not persist.
  Check whether the user exists. Do not trust the status code alone.
  Account and self-service flows do surface an error. The 201 issue is
  specific to the Admin REST path.
- **Latency when the SCIM server is down.** Admin and account events
  send to the SCIM server inside the person's request, under every
  `rollback-strategy`, including `never`. So the person waits for the
  retries. These calls make up to 3 attempts, with a 3-second connect
  timeout and a 10-second read timeout. Against a server that answers
  5xx, the request waits about 1.3 seconds before it fails. Against a
  server that does not answer, it can wait about 43 seconds. Then the
  strategy decides: `never` keeps the change, and the other strategies
  roll it back. A SCIM server that takes more than 10 seconds for one
  write fails the call.

### Sync behavior

The plugin implements `ImportSynchronization`, so this component appears
under *User Federation → Periodic Sync*. These settings control what
happens during a manual or scheduled sync of *this SCIM provider
component*. That is, they control what happens when the plugin syncs
state with the SCIM server. They do not control LDAP-federation sync.
The LDAP component controls that.

| Name | Type | Default | Description |
| --- | --- | --- | --- |
| `sync-import` | bool | `false` | When true, the plugin fetches users and groups from the SCIM server during sync and acts on each one, per `sync-import-action`. |
| `sync-import-action` | enum | `CREATE_LOCAL` | What to do when a remote SCIM user or group has no local Keycloak counterpart. Options: `NOTHING` (log only), `CREATE_LOCAL` (add to Keycloak), `DELETE_REMOTE` (remove from SCIM). Choose `DELETE_REMOTE` only for one-way deployments where Keycloak is the source of truth. |
| `sync-refresh` | bool | `false` | Push eligible local users and groups to the SCIM server. This can create unmapped enabled users regardless of `user-provision-on-update`. With `group-patchOp=true`, group refresh omits membership. Combine with `sync-import=false` for outbound-only sync. |
| `sync-on-error` | enum | `auto` | How the plugin handles a per-record failure in the sync loop. `auto` (default): the plugin skips the record and continues on a bad mapping, malformed data, a non-throttling 4xx response, or a 429 throttling response. It stops the run on an unreachable server or a 5xx response, since every remaining record would fail the same way. `continue`: always skip the failed record and keep going. `stop`: abort on the first failure of any kind. Options: `auto`, `continue`, `stop`. Against a SCIM server that throttles persistently, `auto` retries and skips one record after another, instead of aborting early. This can make a sync take much longer to finish, instead of failing fast. |
| `sync-page-size` | int (string) | `50` | Number of users the plugin reads and pushes per `sync-refresh` transaction. This also sets how many throttled users in a row stop the run. Must be a whole number greater than zero. |
| `sync-page-max-seconds` | int (string) | `45` | Wall-clock limit for one `sync-refresh` page, checked between users. If a page runs past this limit, the plugin commits the work it already did, and the next page continues. Must be a whole number greater than zero. |

`sync-on-error` governs both the import half and the refresh half of a
sync. It is independent of `rollback-strategy`, which covers interactive
events only. A sync never rolls back records it already applied. It only
skips or stops.

Both `sync-import` and `sync-refresh` are off by default. If you trigger a
sync on this component without turning on at least one of them, the sync
does nothing and returns an empty result. The plugin logs a line to say
so, because an empty result alone looks the same as a sync that ran and
found no work.

The plugin rejects a bad `sync-page-size` or `sync-page-max-seconds` when
you save the component, through the admin console or the REST API. A
realm imported from a file skips this check, so a stored value can still
be unusable. At sync time, the plugin falls back to the default for an
unusable stored value, and logs a warning naming the component and the
bad value.

#### Periodic sync and role refresh

Keycloak has two periodic sync types for this component, under *User
Federation → Periodic Sync*. With `sync-refresh=true` they do different
work:

| Sync type | What it sends | Suggested period |
| --- | --- | --- |
| *Full sync* | Every eligible user, then the import and group stages | Once a day |
| *Changed users sync* | New users, and mapped users whose SCIM body changed. No import and no groups | Every 15 minutes |

- The syncs are the safety net for changes that no event sends: a role
  change that a node did not send before it stopped, a change by a
  workflow step or another provider, or any change on Keycloak 26.0 to
  26.3, where internal events do not name the user. See
  [SCIM roles](#scim-roles).
- The changed users sync compares each mapped user's SCIM body with a hash
  of the last body sent. With no change, it sends nothing. When most
  bodies change, for example after a change to `user-extension-mappings`
  or a plugin upgrade, it costs the same as a full sync.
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

#### How sync-refresh pages through users

`sync-refresh` commits one page of users per transaction, instead of pushing
every user in a realm in a single transaction. A failure costs only the page
it happened in. Pages already committed keep their SCIM mappings.

The plugin reads users from Keycloak's local user table, in username
order, one page at a time. Compared to earlier versions, this changes
what refresh does:

- **Service accounts are not refreshed.** Earlier versions pushed enabled
  service-account users. The plugin leaves them out now. Their existing
  SCIM records stop receiving updates, but the plugin does not delete
  them.
- **Refresh only examines users with a local row.** LDAP federation must run
  with `Import Users = ON`, which the plugin already requires (see
  [LDAP federation support](ldap-federation-support.md)). Refresh no longer
  imports directory users it has never seen. LDAP synchronization does that,
  and the `scim-ldap-sync` mapper pushes them from there.
- **Removing users is the reconciler's job.** The plugin skips a user
  whose directory entry is gone, when Keycloak's user cache does not have
  them. If the cache still has the user, the plugin pushes them as an
  ordinary update, and the reconciler deprovisions them later. In that
  case, the plugin may push attribute values stored locally, rather than
  current directory values.
- **Skipped users no longer count as updated.** Earlier versions counted
  a user excluded by `scim-skip` or `propagation-role` in the sync
  result's `updated` total. The plugin no longer counts them. What the
  plugin actually propagates does not change.
- **A refresh that stops early now reports a failure.** Earlier versions
  did not flag this in the result. The sync result now records a failure.
  The log names the cursor where the run stopped, and the reason.
- **Groups still refresh in one transaction.** Keycloak has no paged way to
  list every group. The plugin logs a warning when a realm has more than 500
  groups. Refreshing that many groups in one transaction may exceed the
  transaction timeout.

**Transaction timeout.** Paging does not let you lower it. Keycloak wraps the
whole sync in a transaction of its own. It cancels that transaction at the
global timeout, even though the transaction sits idle while the pages run
underneath it. A sync that outlasts the timeout still pushes every user and
keeps every mapping the pages committed, but Keycloak still reports the sync
as failed. Keep the timeout above the time a full sync takes. Paging is not a
way to shorten it.

What paging changes is the cost of a failure. Pages that already committed
keep their SCIM mappings, so a re-run repeats work instead of starting from
nothing.

**Retry and timeouts during a sync.** Every part of a sync retries a failed
call up to 3 times, as an interactive event does. Background calls make
10 attempts. Backoff starts at 500 ms and grows to a 5 second cap.

Only the `sync-refresh` pages that push users use shorter HTTP timeouts:

- 1 second to wait for a pooled connection.
- 3 seconds to connect.
- 10 seconds per read.

Import and group refresh keep the normal 30-second timeouts. Import reads a
whole remote list in one response, which can take longer than a single push.

A deployment whose SCIM server takes more than 10 seconds to answer one
write will see failures during a refresh. It will not see those failures
on other paths. Check this first if failures rise after an upgrade.

**Throttling (HTTP 429).** A single 429 no longer stops a run under
`sync-on-error=auto`. The retry already backs off, and one throttled
response does not mean the SCIM server is down. But `sync-page-size`
throttled users in a row does stop the run. This stops the run from
walking the whole population against a SCIM server that throttles every
request, for no result. The streak carries across pages, and resets on
any push, skip, or failure of another kind.

**Rollback strategy does not apply to a sync.** `rollback-strategy` (above)
already covers interactive console and account events only. `sync-refresh`
and `sync-import` no longer run through the dispatcher those events use. The
code now matches what this document already said: a sync never rolls back.
It only skips or stops, governed by `sync-on-error`.

**One sync per component at a time.** A run takes a lease on its component
before it starts and renews it every 30 seconds. A second sync of the same
component, from the scheduler or from an admin, is refused at once and
reports "Synchronization ignored as it's already in progress". A refused
scheduled sync runs at its next period. Two SCIM providers in one realm may
sync at the same time.

A lease outlives a crashed node by at most two minutes. A run that makes no
progress for ten minutes stops renewing, so a run hung in a call that
never returns loses its lease in the same way. No manual step clears a
lease.

During a rolling upgrade, nodes on the old version take no lease and can
still overlap with any run. Upgrade every node.

**What to check on the first run after upgrading.** A few behaviors change
without any configuration change:

- Service accounts stop being refreshed. Check whether any deployment relied
  on that.
- Refresh stops importing directory users it has never seen. On any realm
  that relied on refresh to pull new users in, confirm LDAP synchronization
  is scheduled and the `scim-ldap-sync` mapper is attached.
- The sync result's `updated` count may fall on realms using `scim-skip` or
  `propagation-role`. What is actually propagated does not change.
- A refresh that stops before finishing the realm's users now reports a
  failure, with the reason in the log. Check the log, not only the result
  counters.

### PATCH vs PUT preferences

To update an existing SCIM resource, the plugin can issue either PUT
(full replace) or PATCH (selective). Users use PUT by default. Groups use
PATCH by default.

| Name | Type | Default | Description |
| --- | --- | --- | --- |
| `user-patchOp` | bool | `false` | When true, user updates use PATCH instead of PUT. The PATCH replaces the same attributes that the PUT sends: `externalId`, `userName`, `displayName`, `name.givenName`, `name.familyName`, `emails`, `active`, and the extension mappings. An attribute with no value is left out. `roles` is not sent, so a component that sends [SCIM roles](#scim-roles) must keep this `false`. |
| `group-patchOp` | bool | `true` | When true (default), group updates use PATCH, and a membership change uses a single-member PATCH when both mappings exist. When false, group updates and membership changes PUT the whole group, and the plugin falls back to PATCH automatically on a 405 Method Not Allowed response from PUT. With `false`, the plugin does not send group membership from a federated (LDAP) provider. See [`ldap-federation-support.md`](ldap-federation-support.md). |

### User identity mapping

| Name | Type | Default | Description |
| --- | --- | --- | --- |
| `username-source` | enum | `username` | Which Keycloak attribute fills the SCIM `userName` field. Options: `username`, `email`. Use `email` if the SCIM server expects email-style identifiers. Falls back to the user's `username` if you select `email` but the user has no email set. |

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
- User creation, including recovery, sends `roles` in the POST. Subsequent
  PUTs replace the entire user, including roles. User PATCH omits `roles`.
  Keep `user-patchOp=false` to propagate changes to roles after creation.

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

- It runs about `scim.roles.refreshDelaySeconds` after the first request
  (default 60 seconds). A request that comes before the refresh starts
  joins it. So many changes in a short time make one refresh.
- It runs for each SCIM component with `enabled=true` and
  `propagation-user=true`. It runs even if `sync-refresh` is `false`.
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
- identity provider mappers (group memberships are sent on Keycloak 26.4
  and later, and a brokered login sends a changed user, see
  [scim event listener](#scim-event-listener))
- workflow steps and other providers (a direct role change is sent on
  Keycloak 26.4 and later, and a workflow step on 26.6 and later, see
  [scim event listener](#scim-event-listener))
- a client deleted through dynamic client registration
- realm imports and partial imports
- direct database edits

The server gets such a change at the next write of the user or at the next
periodic sync. A node keeps pending role refreshes in memory. If a node
stops before its refresh runs, that change also waits for the periodic
sync. See [Sync behavior](#sync-behavior) for the daily periodic sync.

### Group filtering

| Name | Type | Default | Description |
| --- | --- | --- | --- |
| `propagation-role` | string | — | Realm role name. When set, the plugin propagates only users who have this role, the same way on both events and sync. Leave empty (default) to propagate all users. If the named role does not exist in the realm, the plugin propagates no users (fail-closed), and logs a warning. This setting gates users only. To exclude an individual user or group regardless, use the `scim-skip` attribute. |

### Group name filter

The `group-filter` setting accepts a Java regular expression that limits which
groups are propagated to the SCIM server. Leave it empty (the default) to
propagate all groups. When a value is set, only groups whose display name
matches the pattern are sent.

**Matching semantics.** The pattern uses *full-match* semantics, equivalent to
`String.matches(pattern)` in Java, which anchors the expression to the entire
display name. The pattern must therefore cover the whole string:

| Pattern | Matches | Does not match |
| --- | --- | --- |
| `engineering` | `engineering` | `engineering-leads`, `uk-engineering` |
| `engineering.*` | `engineering`, `engineering-leads` | `uk-engineering` |
| `.*engineering.*` | `engineering`, `engineering-leads`, `uk-engineering` | `ops` |
| `^(eng\|ops).*` | `engineering`, `ops-leads` | `finance` |

The plugin validates the pattern at component save time. An invalid regular
expression (such as `[unclosed`) is rejected with a `ComponentValidationException`
before the component is stored. A nonblank pattern must also match at least one
existing group in the current realm, including nested groups; otherwise saving
is rejected. Create or import a matching group before configuring the filter.
This existence check runs only when saving the configuration, not when groups
are subsequently renamed or deleted. Realm imports bypass this validation.

**Where the filter is applied.** The filter runs on every propagation path:

- **Admin-REST events** — group create and update events check the group name
  before pushing to the SCIM server.
- **Group membership changes** — when a user joins or leaves a group, the
  membership PATCH is also checked against the filter. If the group does not
  match, the PATCH is suppressed.
- **LDAP federation import** — group provisioning during LDAP user import
  (`scim-ldap-sync` mapper) checks the filter before each group operation.
- **Sync (sync-refresh)** — the group refresh stage skips any group whose name
  does not match.

**Delete behavior.** The filter gates *new outbound state*. If a group was
already synced before the filter was introduced (or before it was tightened),
its `SCIM_RESOURCE` mapping still exists. A subsequent admin delete of that
group propagates as `DELETE /Groups/{id}` regardless of the filter, because the
mapping is the signal that the group was pushed. Only create and update
operations are suppressed.

**Membership backfill.** Memberships skipped while the filter is active are not
backfilled automatically. If you remove or widen the filter later, run a
`sync-refresh` to push any missing membership state to the SCIM server.

**Examples:**

Propagate only groups in the `team-` namespace:
`group-filter = team-.*`

Propagate groups named exactly `engineering` or `operations`:
`group-filter = engineering|operations`

Propagate all groups (the default; leave the field empty):
`group-filter =`

### Sub-group-of filter

The `group-subgroup-of` setting accepts a **group display name** or an **absolute
group path** starting with `/`. When set, only groups that are a direct or indirect
descendant of a matching container are propagated to the SCIM server. Leave it empty (the default) to
propagate all groups regardless of their position in the hierarchy.

At component save time, a nonblank value must match the exact, case-sensitive
name or full path of an existing group in the current realm, including nested groups.
Surrounding whitespace in the setting is trimmed; the value is not a regular
expression. If no group matches, saving is rejected with a validation message.
Create or import the container group first. This check runs only when saving
the configuration; realm imports bypass it, and later group renames or deletions
are not prevented.

**Matching semantics.** After trimming, values starting with `/` are compared
against each ancestor's full Keycloak group path. Other values are compared
against `GroupModel.getName()`, preserving name-based matching anywhere in the
hierarchy. Both comparisons use exact, case-sensitive equality, not prefix or
regular-expression matching. Trailing slashes are not normalized.
The plugin walks the ancestor chain upward from the
group's immediate parent via repeated calls to `getParent()` until a match is
found or the root is reached:

| Group | Setting value | Result |
| --- | --- | --- |
| `Customers` (top-level) | `Customers` | **skipped** — container itself is not propagated |
| `acme-corp` (child of `Customers`) | `Customers` | propagated |
| `acme-corp-admins` (grandchild of `Customers`) | `Customers` | propagated |
| `rbac-admins` (child of `RBAC-Groups`) | `Customers` | **skipped** — no matching ancestor |
| `top-level-group` (no parent) | `Customers` | **skipped** — no ancestor chain |
| `/customers/customer1/team-a` | `/customers/customer1` | propagated |
| `/customers/customer1/team-a/subteam` | `/customers/customer1` | propagated |
| `/customers/customer1` | `/customers/customer1` | **skipped** — container itself |
| `/customers/customer10/team-a` | `/customers/customer1` | **skipped** — different container |
| `/other/customers/customer1/team-a` | `/customers/customer1` | **skipped** — different full path |

**Where the filter is applied.** The filter runs on every propagation path —
admin-REST events, group membership changes, LDAP federation import, and
sync — identical to `group-filter`.

**Combining with `group-filter`.** When both settings are configured, a group
must satisfy **both** conditions to be propagated. Each check contributes
independently to the skip decision:

```text
# Propagate only groups under Customers whose name starts with "acme-"
group-subgroup-of = Customers
group-filter      = acme-.*
```

**Delete behavior.** The filter gates new outbound state only. A group that was
previously synced (before the filter was introduced or tightened) retains its
`SCIM_RESOURCE` mapping, and a subsequent admin deletion still propagates as
`DELETE /Groups/{id}`.

**Membership backfill.** Memberships skipped while the filter is active are not
backfilled automatically. Run a `sync-refresh` after removing or widening the
filter to reconcile missing membership state.

**Examples.**

Propagate only groups that are descendants of `Customers`:
`group-subgroup-of = Customers`

Propagate only descendants of the specific container at `/customers/customer1`:
`group-subgroup-of = /customers/customer1`

Propagate only groups under `Customers` whose name starts with `Customers-`:

```text
group-subgroup-of = Customers
group-filter      = Customers-.*
```

Propagate all groups (the default; leave the field empty):
`group-subgroup-of =`

### User extension attributes

This setting maps Keycloak user attributes to SCIM extension-schema
attributes. The plugin pushes them outbound on create, update, refresh,
and `/Bulk` sync.

| Name | Type | Default | Description |
| --- | --- | --- | --- |
| `user-extension-mappings` | multivalued string | — | One mapping per row. Each row uses the grammar `<keycloakAttr> = <scimSchemaUrn>:<attr> [; type=<t>] [; multi]`. See below. |

**Row grammar.**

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
  serialising it. Supported types: `string` (default), `boolean`,
  `integer`, `decimal`, `dateTime`, `reference`. Enterprise User fields
  must use `string` (the default; do not set `type=`).
- `multi` (optional): reads all attribute values through
  `UserModel.getAttributes()` and emits a JSON array. Not allowed on
  Enterprise User fields.

The `type=…` and `multi` modifiers may appear in either order, separated
by `;`. Blank rows are ignored. The plugin rejects a malformed row at
component save time, with a `ComponentValidationException`. If a bad row
somehow reaches runtime, the plugin skips it, logs a WARN, and treats
the whole mapping table as empty.

**Constraints specific to Enterprise User fields.**

| Enterprise User field | Description |
| --- | --- |
| `employeeNumber` | Employee number (string) |
| `costCenter` | Cost centre (string) |
| `organization` | Organisation name (string) |
| `division` | Division name (string) |
| `department` | Department name (string) |

This setting maps only these five Enterprise User fields. The SCIM SDK
exposes only these five, so the plugin does not surface the rest of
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

The plugin pushes values outbound on every user create, update, refresh,
and bulk-create operation. By default, the component has no mappings.

**Prerequisite: the source attribute must exist on the user.** A
mapping only *forwards* a Keycloak user attribute. It does not create
one. On Keycloak 25+, the realm's declarative **User Profile** drops any
attribute it does not recognise. So each `<keycloakAttr>` you map must
be permitted. Do one of the following:

- Declare it in the realm User Profile.
- Set the realm's **unmanaged attribute policy** to allow it, for
  example `ENABLED`.

Otherwise the left-hand attribute reads back empty, and the
plugin sends nothing. Populate the values themselves through your
LDAP/federation attribute mappers, the admin API, or user-profile
inputs. See
[Headless / automated provisioning](#headless--automated-provisioning)
for how to do both steps through realm configuration.

### Reconciler

The reconciler is an opt-in periodic task that propagates LDAP
deletions to SCIM. It works around upstream Keycloak issue
[#35235](https://github.com/keycloak/keycloak/issues/35235). See
`docs/ldap-federation-support.md` for the design, and
`docs/performance.md` for scale numbers.

| Name | Type | Default | Description |
| --- | --- | --- | --- |
| `reconciler-enabled` | bool | `false` | Master switch. Off by default. Most deployments running unaffected Keycloak versions do not need it. |
| `reconciler-interval-seconds` | int (string) | `86400` (24h) | How often the reconciler task fires. Set in seconds, to match Keycloak's federation-sync convention (`fullSyncPeriod`). |
| `reconciler-stale-threshold-seconds` | int (string) | `172800` (48h) | The plugin treats users whose `ldap-federation-last-seen` attribute is older than this value as absent. |

**Validation rules**, enforced at component save time when
`reconciler-enabled=true`:

- Both interval and threshold must be positive integers.
- Threshold must be strictly greater than interval.
- For every LDAP federation in the realm with a positive
  `fullSyncPeriod`, threshold must be strictly greater than that
  federation's sync period. Otherwise the reconciler would delete
  users that the federation simply had not had time to re-observe.

A bad combination throws `ComponentValidationException` at save time.

### OAuth 2.0 client_credentials

When `auth-mode=CLIENT_CREDENTIALS`, the plugin mints a bearer token
from the configured token endpoint and sends it as
`Authorization: Bearer <token>` on every outbound SCIM request.

**Setup steps:**

1. Set `auth-mode` to `CLIENT_CREDENTIALS`.
2. Set `oauth-client-id` to the client ID registered on the
   authorization server.
3. Set `oauth-client-secret` to the matching client secret. If your
   Keycloak deployment has a Vault Provider configured, it stores this
   value encrypted, the same as `auth-pass`.
4. Set `oauth-token-endpoint` to the full token endpoint URL, for
   example
   `https://keycloak.example.com/realms/main/protocol/openid-connect/token`.
   The plugin checks this value at component save time: it must be an
   absolute `http` or `https` URL with a host. Saving fails with a
   `ComponentValidationException` if the URL is blank, relative, or
   has no host.
5. Optionally, set `oauth-scope` to a space-separated list of scopes
   to request. When blank (the default), the plugin omits the `scope`
   parameter from the token request.

**Token request format.** The plugin sends a `POST` to the token
endpoint with:

- `Authorization: Basic <base64(URLEncode(clientId):URLEncode(clientSecret))>`,
  using RFC 6749 §2.3.1 `client_secret_basic` client authentication.
- Body `grant_type=client_credentials` (plus `scope=…` when set).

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

**What is not supported for CLIENT_CREDENTIALS.** Each omission below
is deliberate. The team considered each one and deferred it until
there is a concrete need:

- **No OIDC discovery.** You must supply the token endpoint URL
  directly. The plugin does not fetch or follow
  `.well-known/openid-configuration`.
- **No `client_secret_post`.** The plugin supports only
  `client_secret_basic` (RFC 6749 §2.3.1).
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

## Headless / automated provisioning

You can configure everything above without the Admin Console. The SCIM
provider is an ordinary **User Storage Provider component**
(`providerType=org.keycloak.storage.UserStorageProvider`,
`providerId=scim`). Its settings form a map of `key → list-of-strings`.

> **The one gotcha:** `user-extension-mappings`, and any other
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
          "auth-mode": ["BEARER"],
          "auth-pass": ["${SCIM_TOKEN}"],
          "propagation-user": ["true"],
          "user-extension-mappings": [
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
  -s 'config.auth-mode=["BEARER"]' \
  -s 'config.auth-pass=["'"$SCIM_TOKEN"'"]' \
  -s 'config.user-extension-mappings=["dept = urn:ietf:params:scim:schemas:extension:enterprise:2.0:User:department","active = urn:example:custom:2.0:User:active ; type=boolean","roles = urn:example:custom:2.0:User:roles ; multi"]'
```

To change mappings on an existing provider: run
`kcadm.sh get components/<id>`, edit the array, then run `kcadm.sh
update components/<id> -s 'config.user-extension-mappings=[…]'`.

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
    "auth-mode": ["BEARER"],
    "auth-pass": ["…token…"],
    "user-extension-mappings": [
      "dept = urn:ietf:params:scim:schemas:extension:enterprise:2.0:User:department",
      "active = urn:example:custom:2.0:User:active ; type=boolean"
    ]
  }
}
```

To update: `GET` the component, change `config.user-extension-mappings`,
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
component in the realm that has `propagation-user=true`.

The mapper can provision users on first import. It never recovers missing
mappings on re-import, including manual full sync. To provision existing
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

**Group memberships from any source.** On Keycloak 26.4 and later, the
listener also catches Keycloak's internal group membership events. These
fire for every membership change, not only for the admin API. Examples:
an identity provider mapper in `FORCE` mode, a workflow `join-group` or
`leave-group` step, or another provider. The listener records each
change, and the plugin sends it once, after the transaction commits, on
the worker pool. A join and a leave of the same group in one transaction
send nothing. When the group grants a SCIM role, the plugin also updates
the user. The realm must use the `scim` listener.

- Admin API changes still go out at once, inside the request, so that
  `rollback-strategy` works. They are not sent a second time.
- LDAP imports are not sent a second time either. The `scim-ldap-sync`
  mapper sends their memberships.
- On Keycloak 26.0 to 26.3, these events do not name the user, so the
  plugin does not use them. Only admin API membership changes are sent.
- A failure after the commit is logged as a warning and not retried.
  With `group-patchOp=false`, the next group update or sync with
  `sync-refresh=true` sends the full member list and corrects it. With
  `group-patchOp=true` (the default), a sync does not send members, so
  the membership stays wrong until it changes again.

**Role changes and workflow steps.** Newer Keycloak versions fire more
internal events. The plugin finds them at startup and uses them when they
exist:

| Change | Keycloak version | When the plugin sends |
| --- | --- | --- |
| A direct role grant or revoke on a user, from any source | 26.4 and later | After the transaction commits |
| A workflow step on a user | 26.6 and later | At once, because the step has already committed |

- The plugin sends the user only if its SCIM body changed. A role that no
  SCIM role depends on, or a step that changes nothing, sends no request.
- It does not create a user. An unmapped user is skipped. The
  [changed users sync](#periodic-sync-and-role-refresh) creates eligible
  users.
- Workflow steps that fire their own events (`join-group`, `leave-group`,
  `grant-role`, `revoke-role`, `delete-user`) are handled by those events.
  Every other step on a user, including a custom step, can send it.
- An admin or account change still sends the user at once, inside the
  request. The role events of that request (for example the default role
  of a new user) do not send it a second time.
- On an older version, the plugin logs one line at startup for each event
  type it cannot use. Those changes wait for the next sync.

**User deletes from any source.** The listener catches Keycloak's
internal user-removal events. So it sends every user delete that fires
one: the admin API, account self-deletion, a workflow delete step,
partial import, removal of a managed organization member, and Keycloak's
removal of an LDAP user whose entry is gone (when *Remove invalid users*
is on, the default). Keycloak fires one of two events, depending on the
path, and sometimes both. The plugin sends each delete once.

- The delete goes out at once, inside the delete's transaction, so that
  `rollback-strategy` works.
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
restrict *which* users propagate, use the `propagation-role` component
setting. It applies the same way on both the event and sync paths.

## /scim-reconcile/* REST endpoint

This realm-scoped endpoint is mounted at
`/realms/{realm}/scim-reconcile/...` by
`ScimReconcileResourceProviderFactory`.

| Method | Path | Query | Description |
| --- | --- | --- | --- |
| `POST` | `/{componentId}` | `thresholdHours` (optional, default 48) | Forces a reconciliation pass for the SCIM provider component with the given ID. Returns `200 {"deleted": N, "groupsDeleted": D, "userDeleteMode": "delete"\|"deactivate"}`. `deleted` counts user deprovision operations: SCIM DELETE calls, or in-place `active: false` deactivations when the component has `delete-mode=deactivate` (`userDeleteMode` names which of the two happened). `groupsDeleted` counts federated groups with zero local members that the group phase deleted. The `thresholdHours` query parameter overrides `reconciler-stale-threshold-seconds` for this one call. Use it for operator-driven cleanups after a known LDAP cleanup. |
| `GET` | `/metrics` | — | Returns a plain-text summary of `ScimClient.create` per-phase timing counters (applyModel, query, http send, applyResponse, saveMapping). Useful for live diagnostics. Counters accumulate across the JVM lifetime. The last line, `SCIM async work pending: N`, gives the async SCIM tasks and `/Bulk` operations on this node that are queued or running. It is a live value, not a counter, and reset does not change it. Integration tests wait for it to be zero before they check that a call did not occur. |
| `POST` | `/metrics/reset` | — | Zeros the metrics counters. The performance test harness uses this between scenarios. |

### Caller authentication

Keycloak does not authenticate `RealmResourceProvider` routes, so the
provider checks the caller itself. All three routes above apply the
same rule.

The caller sends an `Authorization: Bearer <access token>` header. The
token must be issued by the realm named in the request path. Keycloak
verifies a bearer token against the realm of the current request. So a
token minted by the `master` realm does not authenticate a request to
`/realms/other/scim-reconcile/...`. To call the endpoint for realm `X`,
use a user or a client service account that lives in realm `X`.

The authenticated user must hold the realm's `manage-users` admin role.
In an ordinary realm, that role lives on the `realm-management` client.
The `master` realm has no `realm-management` client. There, the same
role lives on the `master-realm` client, and the `admin` realm role
includes it as a composite. Composite and group-inherited roles both
count, so `realm-admin` in an ordinary realm and `admin` in `master`
also pass.

Responses:

- `401`, with a JSON error body, when the `Authorization` header is
  missing, or the token does not verify against this realm.
- `403`, when the token verifies but its user lacks `manage-users`.

A typical operator setup uses a confidential client in the target
realm, with service accounts enabled, and grants its service-account
user `realm-management` `manage-users`. Fetch a token from that realm's
token endpoint with the `client_credentials` grant.

## User attributes the plugin uses

| Attribute | Set by | Read by | Purpose |
| --- | --- | --- | --- |
| `scim-skip` | operator (manual) | `UserAdapter.apply`, `GroupAdapter.apply` | Set this to `"true"` on a user or group to opt it out of SCIM propagation. The mapper still fires for it, but propagation stops there. Useful for service accounts, internal admin users, or to exclude one member of a `propagation-role`-eligible group. |
| `ldap-federation-last-seen` | `ScimLdapStorageMapper.onImportUserFromLDAP` | `StaleAttributeWitness` (the reconciler) | ISO-8601 timestamp of the last time Keycloak's LDAP federation observed this user. The reconciler treats a user as absent when this attribute is older than `reconciler-stale-threshold-seconds`, and propagates deprovisioning (SCIM DELETE, or deactivation under `delete-mode=deactivate`). |

## JVM system properties

The plugin reads these settings from `System.getProperty(...)` at
runtime. Set them with `-D…` JVM flags on the Keycloak process.

| Property | Default | Where used | Description |
| --- | --- | --- | --- |
| `scim.dispatch.threads` | `8` | `ScimDispatcher` | Size of the worker pool that processes async SCIM operations (LDAP-import propagation and reconciler-batch deletes). This pool is JVM-global. It also sizes the `/Bulk` lane's worker pool when `bulk-enabled` is on. So with bulk enabled, the total dispatch thread budget is roughly double: one pool per lane. Higher values increase parallel throughput against the SCIM server, at the cost of more concurrent connections. Most SCIM servers tolerate 8 to 16 threads. Raise this only if you have headroom on both sides. |
| `scim.dispatch.queueCapacity` | `256` | `ScimDispatcher` / bulk lane | Bounded queue depth between producers and the worker pool. Each lane has its own queue of this size. When the queue is full, the producer **blocks** (back-pressure) instead of buffering without limit. This is what bounds the dispatch memory footprint to roughly this many tasks, regardless of sync size. Raising it loosens the memory bound, for more burst headroom. |
| `scim.dispatch.blockWarnMs` | `10000` | `ScimDispatcher` / bulk lane | How long a producer may stay blocked on a full queue before the plugin logs a back-pressure WARN and bumps a counter. A rising count signals a slow or wedged SCIM server that is throttling syncs. |
| `scim.dispatch.bulkBatchSize` | `20` | bulk lane | Maximum number of SCIM operations the plugin combines into one `/Bulk` request (K). Must be at most the SCIM server's advertised `maxOperations`. An oversize batch draws a whole-request `413` or `400`, and that batch's creates are lost for that round. Set K conservatively. The plugin does not auto-discover this limit. Only relevant when a component has `bulk-enabled=true`. |
| `scim.roles.refreshDelaySeconds` | `60` | `RoleRefreshScheduler` | Seconds between a role-structure change and the role refresh it requests. Several changes within this time make one refresh. |
| `scim.http.maxConcurrent` | `32` | `KeycloakWireTransport` | The most SCIM requests that can be open at once on Keycloak's HTTP client, for all components on this node. A request that waits longer than its pool-lease timeout for a slot fails as a transient fault and is retried. Keycloak's `spi-connections-http-client-default-*` options set the connection pool, the proxy mappings, the truststore, and the hostname verification policy for these requests. Applies to create, replace, PATCH, delete, and get. |
| `scim.tls.insecureHostnameVerification` | `false` | `ScimClient` | Applies only to `/Bulk` requests and the list import. Other SCIM requests use Keycloak's HTTP client and its hostname verification policy. A later release removes this property. When `true`, disables TLS hostname verification on those requests. The plugin then accepts any certificate the SCIM server presents, regardless of CN/SAN. Use this only as an escape hatch for development environments, internal CAs with CN drift, or explicitly-trusted self-signed setups. **Leave `false` in production.** With verification off, an attacker can position itself between the plugin and the SCIM server. It can then present a valid certificate for any domain, impersonate the SCIM server, and harvest bearer tokens. |
| `scim.sync.lease.simulateCrash` | `false` | `ScimSync` | Test aid. When `true`, a sync run takes its lease and then behaves as a crashed holder: no heartbeat, no release. Later syncs of that component are refused for 120 seconds, and a run longer than that can overlap the next one. The plugin logs a warning on every sync while it is set. Leave it unset in production. |
| `scim.sync.lease.simulateCrashAgeSeconds` | `0` | `ScimSync` | Test aid, used only with `scim.sync.lease.simulateCrash`. The crashed run records its last renewal this many seconds in the past, so its lease goes stale sooner. An integration test uses it to avoid a 120-second wait. Leave it unset in production. |
| `keycloak.image` | `quay.io/keycloak/keycloak:26.0.8` | integration tests | Overrides the Keycloak container image the test harness uses. The CI matrix uses this to verify both the minimum and the latest tested 26.x release. Not relevant to production. |
| `it.roles.refreshDelaySeconds` | `86400` (`1` in `performanceTest`) | integration and performance tests | Sets `scim.roles.refreshDelaySeconds` on the shared test Keycloak. The long default keeps a role refresh from one test out of later tests. Not relevant to production. |
| `-PitSharedKeycloak` (Gradle) | `true` | `integrationTest` | When `true`, each test fork keeps one Keycloak across test classes, and each class deletes its realms at the end. When `false`, each class runs in a new JVM with its own Keycloak: full isolation, but about 30% slower. The directory server and the SCIM sink start once per class in both modes. Not relevant to production. |
| `-PitForks` (Gradle) | one per two CPU cores, 1 to 4 | `integrationTest` | How many test forks run at once. Each fork runs its own containers. Use `1` when Docker has little CPU or memory, for example Docker Desktop on a laptop. Not relevant to production. |

## What's NOT configurable (by design)

- **Retry policy.** `ScimClient` retries `ProcessingException` and
  `IORuntimeException` (network-level errors), plus 429 and 5xx
  responses. Background calls make up to 10 attempts, with exponential
  backoff that starts at 500 ms and has no cap. This covers the LDAP
  mapper, the bulk lane, and the reconciler. No person waits for them.
  Every part of a sync, and every admin or account event, makes up to 3
  attempts instead. Its backoff also starts at 500 ms, but is capped at
  5 s. The smaller budget keeps one failing resource from holding a sync
  transaction open for minutes, and keeps a person from waiting for
  minutes on a failing SCIM server.
  This value is hardcoded. A tunable setting here would invite
  per-deployment drift, without a clear benefit.
- **HTTP timeouts.** Background calls, import, and group refresh use 30 s
  for connect, request, and socket, in `ScimClient.genScimClientConfig`. A
  `sync-refresh` page and an admin or account event use shorter timeouts
  instead: 1 s to get a pooled connection, 3 s to connect, and 10 s to
  read.
- **`/Bulk` scope.** SCIM `/Bulk` batching is available only for the
  federation-sync user **create** path (opt-in through the
  `bulk-enabled` component flag, see above). Replace, delete, and
  group-membership operations still send one HTTP request each.
  Extending `/Bulk` to them is a deferred follow-up, pending the
  performance data in `docs/performance.md`.
- **Async dispatch on/off.** The LDAP-import path is always async,
  since the v0.x performance work. The plugin keeps the synchronous
  `ScimDispatcher.run` method for the reconciler endpoint, which needs
  to return a count synchronously.
- **OAuth token-endpoint retry on 5xx.** When `auth-mode=CLIENT_CREDENTIALS`,
  a failed token fetch (a network error, or 5xx from the authorization
  server) surfaces immediately as an error on the calling SCIM
  operation. There is no retry loop for the token request itself.
  This matches the SCIM-server no-retry gap above.
- **OAuth proactive refresh.** Token refresh is lazy. The plugin
  replaces the cached token only when `expires_in − 30s` has elapsed,
  or when it receives a 401/403 from the SCIM server. There is no
  background thread that refreshes ahead of expiry.
