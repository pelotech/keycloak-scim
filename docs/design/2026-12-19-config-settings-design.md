# Clear configuration settings

Status: design, 2026-12-19.

## Problem

The SCIM component has 32 settings, and the plugin has 8 JVM system
properties. They grew one at a time, and they are hard to read:

- **Names that mislead.** `propagation-user` and `propagation-group` are
  on/off switches. `propagation-role` is a filter that takes a role name.
  A reader expects `propagation-group` to be a filter too: "send the
  members of this group". No such setting exists.
- **Mixed key styles.** `group-patchOp` and `user-patchOp` are camelCase.
  The other keys are kebab-case.
- **Different names for one idea.** The user filter is
  `propagation-role`. The group filters are `group-filter` and
  `group-subgroup-of`.
- **No order.** The admin console shows settings in code order.
  `group-patchOp` is far from the other group settings. The user
  settings are spread over the form.
- **Labels that name the method, not the effect.** "Use PATCH for
  groups", "Batch user creates via SCIM /Bulk".
- **Booleans that are really choices.** `group-patchOp` picks PATCH or
  PUT. `sync-import` and `sync-import-action` together pick one of four
  behaviors, and some combinations make no sense.
- **One field for two secrets.** `auth-pass` holds a basic-auth password
  or a bearer token, depending on `auth-mode`.
- **Defaults that disagree.** The form shows `propagation-user` and
  `propagation-group` as on. The code treats a missing key as off. A
  component made with the REST API without those keys sends nothing.
- **A help text that is not true.** `oauth-client-secret` says it uses
  the Keycloak vault. The code never calls the vault.
- **Node settings outside Keycloak's config.** Pool sizes and limits are
  `-D` system properties. Keycloak's own node settings are SPI options
  in `keycloak.conf`, CLI options, or `KC_SPI_…` env vars.
- **A per-server value set per node.** `scim.dispatch.bulkBatchSize`
  must not exceed the SCIM server's `maxOperations`. Two SCIM servers
  can have different limits, but the property applies to all of them.

## Goals

- Each key says what it does, and its area is the first word.
- A setting that picks between behaviors is a list, not a boolean.
- The admin form groups settings by area. Labels and help text are short
  and in Simple Technical English.
- Old keys keep working for at least one release, and a save in the
  admin form never changes a setting by accident.
- A default change affects only new components.
- Node settings are Keycloak SPI options.

## Non-goals

- Attributes on users, groups, and roles that act as settings
  (`scim-skip`, the role attribute `scim=true`). They stay as they are.
- New behavior, except the vault and the save-time checks below.
- Timeouts and retry counts as settings. They stay fixed in code.

## Key map

Keys are kebab-case. The first word is the area: `endpoint`,
`content-type`, and `auth-` for the connection, then `users-`,
`groups-`, `admin-`, `sync-`, and `ldap-reconciler-`. Time values end
in `-seconds`.

A key that keeps its name keeps its value format. Nodes on the old
version read the same key during a rolling upgrade, and a new value
format would break them. For example, an old node reads `sync-import`
with `model.get("sync-import", false)`, so a stored `create-local`
would turn import off there. So `auth-mode` becomes `auth-method`, and
`sync-import` with `sync-import-action` becomes `sync-import-mode`.

### Connection

| Old key | New key | Type | Old value → new value |
|---|---|---|---|
| `endpoint` | `endpoint` | string | same |
| `content-type` | `content-type` | list | same |
| `auth-mode` | `auth-method` | list | `NONE` → `none`, `BASIC_AUTH` → `basic`, `BEARER` → `bearer`, `CLIENT_CREDENTIALS` → `oauth-client-credentials` |
| `auth-user` | `auth-basic-username` | string | same |
| `auth-pass` | `auth-basic-password` when `auth-method` is `BASIC_AUTH`; `auth-bearer-token` when it is `BEARER` | secret | same |
| `oauth-token-endpoint` | `auth-oauth-token-url` | string | same |
| `oauth-client-id` | `auth-oauth-client-id` | string | same |
| `oauth-client-secret` | `auth-oauth-client-secret` | secret | same |
| `oauth-scope` | `auth-oauth-scope` | string | same |

### Users

| Old key | New key | Type | Old value → new value |
|---|---|---|---|
| `propagation-user` | `users-enabled` | boolean | same |
| `propagation-role` | `users-required-role` | role name | same |
| `username-source` | `users-username-source` | list | same |
| `user-patchOp` | `users-update-method` | `put` \| `patch` | `false` → `put`, `true` → `patch` |
| `user-provision-on-update` | `users-create-on-update` | boolean | same |
| `delete-mode` | `users-removal` | `deactivate` \| `delete` | same |
| `user-extension-mappings` | `users-extension-attributes` | multivalued | same |
| `bulk-enabled` | `users-bulk-create` | boolean | same |
| `-Dscim.dispatch.bulkBatchSize` | `users-bulk-batch-size` | integer | same |

### Groups

| Old key | New key | Type | Old value → new value |
|---|---|---|---|
| `propagation-group` | `groups-enabled` | boolean | same |
| `group-filter` | `groups-name-regex` | regex | same |
| `group-subgroup-of` | `groups-under` | name or path | same |
| `group-patchOp` | `groups-update-method` | `patch` \| `put` | `true` → `patch`, `false` → `put` |

### Failures during admin changes

| Old key | New key | Type | Old value → new value |
|---|---|---|---|
| `rollback-strategy` | `admin-on-failure` | list | `never` → `keep-change`, `always` → `undo-change`, `critical-only` → `undo-if-temporary` |

`undo-if-temporary` replaces the name `undo-if-unreachable` from the
first draft. The old `critical-only` also undoes on a 5xx and a 429,
and the server is reachable in both cases.

### Sync

| Old key | New key | Type | Old value → new value |
|---|---|---|---|
| `sync-import` + `sync-import-action` | `sync-import-mode` | `off` \| `match-only` \| `create-local` \| `delete-remote` | `false` → `off`; `true` with `NOTHING` → `match-only`; `true` with `CREATE_LOCAL` → `create-local`; `true` with `DELETE_REMOTE` → `delete-remote`; `true` with no action → `match-only` |
| `sync-import-page-size` | `sync-import-page-size` | integer | same |
| `sync-refresh` | `sync-export` | boolean | same |
| `sync-page-size` | `sync-export-page-size` | integer | same |
| `sync-page-max-seconds` | `sync-export-page-max-seconds` | integer | same |
| `sync-on-error` | `sync-on-failure` | `auto` \| `continue` \| `stop` | same |

`true` with no action maps to `match-only`. The old code threw a
`NullPointerException` for each unmatched resource
(`ScimClient.java:1602`) and counted it as failed, so it created and
deleted nothing. `match-only` keeps that outcome without the errors.

### LDAP reconciler

| Old key | New key |
|---|---|
| `reconciler-enabled` | `ldap-reconciler-enabled` |
| `reconciler-interval-seconds` | `ldap-reconciler-interval-seconds` |
| `reconciler-stale-threshold-seconds` | `ldap-reconciler-stale-threshold-seconds` |

## Reading the settings

One class, `ScimSettings`, reads all component settings. It is built
from a `ComponentModel` and has typed getters, for example
`groupsUpdateMethod()` returns an enum. It holds the key map above.
No other class reads a SCIM setting key or knows an old name.
The about 60 `model.get("…")` calls in 10 files move to it. It also
has `enabled()` for Keycloak's own `enabled` key, which is not renamed.

A getter reads the new key. When the new key is missing, it reads the
old key and maps the old value. When both are missing, it returns the
default. Booleans are read the same way everywhere. Today
`ScimSync.java:111` compares with `"true"` exactly, and other reads do
not.

## Moving stored keys

Reading both keys is not enough. The admin form shows only the new
keys. If a component has `group-patchOp=false` stored and no
`groups-update-method`, the form shows the default, `patch`. A save of
an unrelated field then stores `patch`, and the component changes from
PUT to PATCH. So the stored config must hold the new keys before anyone
opens the form.

The plugin moves keys in two places:

1. **At startup**, on `PostMigrationEvent`, the same point the
   reconciler scan uses. JPA is not ready in `postInit`
   (`ScimStorageProviderFactory.java:593`). For each SCIM component in
   each realm, it writes the new keys from the old ones and keeps the
   old keys. In a rolling upgrade, nodes on the old version still read
   the old keys.
   - It writes only when a new key is missing, in one transaction per
     component. It gives the same result each time it runs, so it takes
     no lease. The sync lease is the wrong tool: taking it would refuse a
     sync, and skipping a leased component would leave it unmoved.
   - When two nodes move one component at once, one write can fail. The
     move logs a WARN and goes on. The next startup, or the next save,
     moves it.
   - Keycloak has no way to write component config without
     `validateConfiguration` (JPA `RealmAdapter.updateComponent` always
     calls it). So the move saves with `realm.updateComponent` and sets
     a session attribute first. All save checks, old and new, skip a
     save that has this attribute, so an old component that fails a
     check is still moved. The save rules below then do
     the move itself.
2. **On each save**, in `validateConfiguration`. Keycloak calls it
   before it copies the config to the database, so a change made there
   is saved (JPA `RealmAdapter.importComponentModel` and
   `updateComponent`, in 26.0.8 and 26.8.2). It runs for the admin
   form, Terraform, the REST API, and realm import
   (`DefaultExportImportManager.importComponents` calls
   `importComponentModel`). `onCreate` and `onUpdate` are not used for
   the move: a realm import does not call `onCreate`, and Keycloak does
   not save changes made in them. The comment at
   `ScimStorageProviderFactory.java:67` says a realm import skips
   `validateConfiguration`; Keycloak's source says otherwise, and the
   realm import IT settles it. The rules compare the incoming config
   with the stored component (`realm.getComponent(id)`; none on create):
   - Only the old key present: copy it to the new key.
   - Only the new key present (a new component, or a new-node save):
     write the old key to match, so nodes on the old version read the
     same value. After each save, both keys are present and agree.
   - Both present, and only one of them changed in this save: the
     changed one wins, and the other is written to match.
   - Both present, both changed, and they differ: the new key wins, and
     the old key is written to match.
   - Both present, neither changed, and they differ: the old key wins.
     Only a save on a node with the old version makes this state. That
     save runs the old code, so it changes the old key and leaves the
     new key as it was. Until the next save on a new node, new nodes
     read the stale new key.
   - So the upgrade notes say: do not edit SCIM components while nodes
     on the old version are running.
   - A clear: Keycloak removes a key that an update sends blank, and
     keeps the old key, because it is undeclared. So a new key that the
     raw stored config had, and the update does not have, was cleared.
     The plugin then removes the old key too. Without this, the old key
     brings the value back. A new key that was never stored is not a
     clear: the move adds it.
   - `users-enabled` and `groups-enabled` are always written. An
     existing component, or a new one with old keys (an import of old
     realm JSON), that has neither the old nor the new switch gets `false`,
     its old effective value. A component with only new keys gets the
     new default, `true`. Because the value is then stored, a later save
     never has to guess.
   - An old value with no new key, for example `auth-pass` while
     `auth-method` is `NONE` or `CLIENT_CREDENTIALS`, is not used. It
     stays until the release that removes the old keys.

Each old key that the plugin copies logs one WARN that names the new
key.

The next major release removes the old keys and the move code. That
release waits until the team confirms that realm JSON and Terraform
use the new names.

How Keycloak treats the old keys once they leave `getConfigProperties()`
(checked in the source of 26.0.8 and 26.8.2):

- An admin GET and a partial export remove undeclared keys
  (`StripSecretsUtils.stripComponentConfigMap`). The admin form never
  sees the old keys, and they cannot leak from there.
- An admin PUT ignores undeclared keys in the request and keeps their
  stored values (`RepresentationToModel.updateComponent`). So a form
  save on a new node keeps the old keys, and the save rules keep them
  equal to the new keys.
- The same rule applies to Terraform and any other REST client. After
  the upgrade, a change to an old key name in an update is silently
  ignored. A create with old keys still works. So the upgrade notes
  say: switch realm JSON and Terraform to the new names before you
  change any value.
- A form save on an old node is the mirror case: the new keys are
  undeclared there, so they keep their stored values. That is the
  "neither changed" case above.
- A full `kc.sh export` writes all config in clear text, declared or
  not. This is true today for all secrets, and does not change.
- A realm import creates realm roles before components, so the
  `users-required-role` check works on import.

## Defaults

A default change affects only new components. When a key is missing,
the startup move writes the old effective value into each existing
component, if that value worked. When the old effective value was a
crash, there is nothing to keep, and the new default applies.

| Setting, key missing | Old effective behavior | New behavior | Pinned? |
|---|---|---|---|
| `users-enabled`, `groups-enabled` | off (form showed on) | on | Yes: existing components get `false` |
| `auth-method` (no `auth-mode` either) | `NullPointerException` on each request (`ScimAuthHeaders.java:44`) | `none` | No: the old behavior was a crash |
| `sync-import-action` with import on | each unmatched resource failed (see Sync) | `match-only` | No: the old behavior was a crash |

With import turned off, `sync-import-mode` stays `off` by default. The list
order puts `match-only` first after `off`, so `create-local` and
`delete-remote` must be chosen on purpose.

The implementation checks every other setting the same way: the code
default against the form default. It adds any other mismatch to this
table and to the upgrade notes. All other defaults stay the same.

## Admin console

### Order

Keycloak shows component settings in code order, with no section
headers. The new order:

1. Connection: `endpoint`, `content-type`, `auth-method`, then the fields
   for each auth mode.
2. Users.
3. Groups.
4. Failures during admin changes.
5. Sync.
6. LDAP reconciler.

### Labels

Each label starts with its area, because the form has no headers:
"Users: send only users with this role", "Groups: update method".

- A switch says what it does when on: "Users: send users",
  "Sync: export to the SCIM server".
- A list or value names what it sets: "Groups: update method",
  "Users: when a user is removed".
- No implementation words such as "propagation", "patchOp", or
  "provision", unless the word is the real name of the feature.

### Help text

Each help text has this pattern, in Simple Technical English:

1. One sentence that says what the setting does.
2. The default, and what it means.
3. The risk, or when to change it, if there is one.
4. Which other setting it works with, by its label.

A long text moves to `docs/configuration.md`, and the help text names
the section, for example "See Configuration: Group filters".

`users-required-role` says: "Optional. Leave empty to send all users."

### Secrets

`auth-basic-password`, `auth-bearer-token`, and
`auth-oauth-client-secret` are marked `secret(true)`. Keycloak then
masks them in admin REST GET responses and partial exports
(`StripSecretsUtils`). A vault reference such as `${vault.x}` is shown
as is.

Today the secret fields use only the `PASSWORD` type. That type masks
the form field, but it does not mask the value in a REST GET or a
partial export. So today any admin who can read the realm's components
can read `auth-pass` and `oauth-client-secret` in clear text. This PR
fixes that, and the release notes say so.

The old secret keys stay stored for the rolling upgrade. They are
undeclared, so Keycloak removes them from GET responses and partial
exports. They do not leak.

On PUT, Keycloak drops a `**********` value before it calls
`validateConfiguration` (`RepresentationToModel.updateComponent`), so
the stored secret stays and the save rules never see the mask. On
create, Keycloak stores a literal `**********`. A create check rejects
that value for the three secret fields.

### Checks on save

`validateConfiguration` gives one clear message per problem. The
checks that exist today run as today. A new check applies only to a
value that changes in this save. An unchanged old
value that a new check would reject does not block a save of another
field, and it does not block the startup move.

- `endpoint` is required and is an absolute `http` or `https` URL.
- The fields that the chosen `auth-method` needs are present.
- Numbers are whole, positive, and inside the limits the help text
  states. For example, `sync-export-page-max-seconds` is below 300.
- `groups-name-regex` compiles and matches at least one group (as
  today). `groups-under` names an existing group (as today).
- `users-required-role`, when set, names an existing realm role. Empty
  stays valid and sends all users. A role deleted later still sends no
  users, as today.
- A secret field on create is not the literal `**********`.
- `users-bulk-create` on with `admin-on-failure` other than
  `keep-change` is rejected. This check exists today
  (`ScimStorageProviderFactory.java:481`); it moves to the new keys.

## Vault

The three secret settings accept a vault reference, for example
`${vault.scim-token}`. The plugin resolves it on each use with
`session.vault().getStringSecret(value).get()`, as Keycloak's LDAP and
SMTP settings do. Keycloak returns a plain value unchanged, so a plain
value works as before. Keycloak's own callers fall back to the raw
string when the vault has no such key, and would then send
`${vault.scim-token}` as the credential. The plugin does not: when the
value is a vault reference and the vault returns nothing, the request
fails with an error that names the key.

The change is in `ScimAuthHeaders` and `OAuthConfig`. The OAuth token
source caches the access token. It must not cache the resolved client secret: it resolves the
secret each time it asks for a new token, so a changed vault secret is
used from the next token request.

## Node settings as SPI options

`ScimEventListenerProviderFactory.init(Config.Scope)` reads the node
settings once. The SPI is `events-listener` and the provider is `scim`.
`dispatch-threads`, `dispatch-queue-capacity`, and
`dispatch-block-warn-seconds` set both pools that read them today: the
dispatcher pool (`ScimDispatcher.java:65`) and the bulk lane
(`ScimBulkLane.java:31`).

| Option | Default | Old `-D` property (read with a WARN) |
|---|---|---|
| `dispatch-threads` | 8 | `scim.dispatch.threads` |
| `dispatch-queue-capacity` | 256 | `scim.dispatch.queueCapacity` |
| `dispatch-block-warn-seconds` | 10 | `scim.dispatch.blockWarnMs` (milliseconds, rounded up) |
| `http-max-concurrent` | 32 | `scim.http.maxConcurrent` |
| `role-refresh-delay-seconds` | 60 | `scim.roles.refreshDelaySeconds` |
| `bulk-drain-size` | 20 | none (see the bulk batch size below) |

Ways to set an option:

- `keycloak.conf`: `spi-events-listener-scim-dispatch-threads=16`
- CLI: `--spi-events-listener-scim-dispatch-threads=16`
- Env: `KC_SPI_EVENTS_LISTENER_SCIM_DISPATCH_THREADS=16`

Newer Keycloak versions (26.8.2 checked) add a form with double dashes:
`spi-events-listener--scim--dispatch-threads` and
`KC_SPI_EVENTS_LISTENER__SCIM__DISPATCH_THREADS`. They still accept the
single-dash form, without a warning. The docs show both. The options are
runtime options: a change needs a restart, not a rebuild.

Keycloak does not show provider options in Server info
(`getConfigMetadata()` has no display there). So at startup the plugin
logs one INFO line with the value and the source (option, old `-D`
property, or default) of each node setting.

`http-max-concurrent` stays a node setting. It limits Keycloak's shared
HTTP pool and the memory for response bodies on the node. A per-server
value would let the total grow with each server.

The pools and the HTTP semaphore are `static final` fields today, set
from `-D` values when the class loads. They are built once from the
values `init` reads. `init` runs before Keycloak accepts requests. The
dispatcher refuses work before `init`, and does not fall back to
defaults in silence.

A bad value (not a number, zero, or negative) stops Keycloak at
startup, with one error that names the option and the value.

`users-bulk-batch-size` is a component setting. When it is missing, the
plugin reads `-Dscim.dispatch.bulkBatchSize`, then uses 20. The bulk
lane drains one batch for all components and then groups it by
component (`ScimBulkLane.java:111-120`). So a component cannot send more
operations in one request than the lane drains.

- A new node option, `bulk-drain-size`, sets how many operations the
  lane drains at once. The default is 20, or the old
  `-Dscim.dispatch.bulkBatchSize` value when that is larger. The default
  is not larger: one thread sends the chunks of a drain one after the
  other, so a larger drain makes a short burst slower. A component with
  a larger `users-bulk-batch-size` needs a larger `bulk-drain-size`.
- A failed chunk or component group is logged and skipped. It does not
  drop the other chunks and groups of the same drain.
- The code that sends one component's group splits it into chunks of
  that component's `users-bulk-batch-size`.
- A save rejects a `users-bulk-batch-size` above the `bulk-drain-size`
  of the node that handles the save. The docs say to set
  `bulk-drain-size` the same on all nodes.
- The drain size bounds the lane's memory, as the batch size does
  today.
- The lane's queue holds at most `dispatch-queue-capacity` operations
  (`ScimBulkLane.java:66`). Startup fails when `bulk-drain-size` is
  larger, with the same kind of error as a bad value.

The test aids `scim.sync.lease.simulateCrash` and
`scim.sync.lease.simulateCrashAgeSeconds` stay `-D` properties.

## Tests

- `ScimSettingsTest`: one row for each old key and value in the key
  map, checking the new key and value. Cases with both keys present,
  equal and different. A setting added to the form but missing from the
  map fails the test.
- Save rules, unit: only the old key changed (old wins); only the new
  key changed (new wins); both changed and differ (new wins); a masked
  secret counts as not changed.
- Startup move, unit: a second run changes nothing; a failed write logs
  and goes on; a missing key with a pinned default gets the old
  effective value; a component that fails a new save check is still
  moved.
- Integration tests:
  - Admin form round trip: a component with old keys and non-default
    values; GET it, change one unrelated field, PUT the whole
    representation back. No other setting changes.
  - Realm import with old keys: both new and old keys are stored, with
    no restart.
  - Bulk batch size: two components with different
    `users-bulk-batch-size` values get bulk requests of their own size.
  - Secret masking: GET returns a masked secret; a PUT with the masked
    value keeps the stored secret.
  - Vault: Keycloak's file vault in the test container. A reference
    works; a missing key gives the clear error.
  - SPI options: `KC_SPI_EVENTS_LISTENER_SCIM_DISPATCH_THREADS` sets the
    pool size; a bad value stops startup.
- Existing tests move to the new keys. A few keep old keys on purpose to
  cover the fallback.

## Docs

- `docs/configuration.md` is rewritten by area, in form order, one table
  per area. The long help texts live here.
- `docs/upgrading-config-keys.md`: the old-to-new key and value tables, the
  default changes, the SPI options, and the steps for realm JSON and
  Terraform.
- `docs/migration-from-mitodl.md`, `docs/performance.md`, and
  `docs/ldap-federation-support.md` use the new names.

## Rollout

Three `feat:` PRs. Each one starts from main after the one before it
merges:

1. Settings and console: `ScimSettings`, the key move, renames, order,
   labels, help text, checks on save, secrets, and default pins. This
   design is in this PR.
2. SPI options, and `users-bulk-batch-size` as a component setting.
3. Vault.

PR 1 is a breaking change: after the upgrade, an update that uses an old
key is ignored. So it ships as 2.0. PR 2 and PR 3 ship as minor
releases. The next major release removes the old keys and the move code.
