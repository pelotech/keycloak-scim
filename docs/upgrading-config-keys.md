# Upgrading the SCIM setting keys

> **3.0 removed the old keys and the old -D properties.** 3.0 does not
> read them and does not move them. This page describes 2.x. Before you
> upgrade to 3.0, start or save each component on 2.x, so that it has
> the new keys. See [Upgrading to 3.0](upgrading-to-3.0.md).

Version 2.0 gives the SCIM provider component new setting keys.
Each key now starts with its area, for example `users-` or `groups-`.
Some values changed too, for example `auth-mode=BEARER` is now
`auth-method=bearer`.

The plugin moves stored components to the new keys on its own. You must
change realm JSON, Terraform, and scripts yourself. Read this page before
you upgrade.

For what each setting does, see [Configuration](configuration.md).
For the other changes in 2.0, see [Upgrading to 2.0](upgrading-to-2.0.md).

## Keycloak version

Plugin 2.0 needs Keycloak 26.5 or later. Upgrade Keycloak first. On an
older Keycloak, stay on plugin 1.11.x. See
[Supported Keycloak versions](configuration.md#supported-keycloak-versions).

## Summary

1. Upgrade all nodes. Do not edit SCIM components while a node on the
   old version runs. See [Rolling upgrade](#rolling-upgrade).
2. At startup, the plugin copies the old keys of each component to the
   new keys. It keeps the old keys.
3. Change realm JSON, Terraform, and scripts to the new keys before you
   change any value. After the upgrade, an update that uses an old key
   is ignored. See [Realm JSON, Terraform, and the REST API](#realm-json-terraform-and-the-rest-api).
4. Check the new [save checks](#new-checks-on-save). A realm import of an
   old file with no `endpoint` now fails.
5. The node settings are now Keycloak options. The old -D properties
   still work, with a WARN. See [Node settings](#node-settings).
6. The next major release removes the old keys.

## Old and new keys

Keys that are not in these tables did not change: `endpoint`,
`content-type`, and `sync-import-page-size`.

### Connection

| Old key | New key | Old value → new value |
| --- | --- | --- |
| `auth-mode` | `auth-method` | `NONE` → `none`, `BASIC_AUTH` → `basic`, `BEARER` → `bearer`, `CLIENT_CREDENTIALS` → `oauth-client-credentials` |
| `auth-user` | `auth-basic-username` | same |
| `auth-pass` | `auth-basic-password` when the method is basic; `auth-bearer-token` when the method is bearer | same |
| `oauth-token-endpoint` | `auth-oauth-token-url` | same |
| `oauth-client-id` | `auth-oauth-client-id` | same |
| `oauth-client-secret` | `auth-oauth-client-secret` | same |
| `oauth-scope` | `auth-oauth-scope` | same |

An `auth-mode` value that is not in the table becomes `none`. The old
`auth-pass` is not moved when the method is `none` or
`oauth-client-credentials`. It stays stored, unused, until the old keys
are removed.

### Users

| Old key | New key | Old value → new value |
| --- | --- | --- |
| `propagation-user` | `users-enabled` | same |
| `propagation-role` | `users-required-role` | same |
| `username-source` | `users-username-source` | same |
| `user-patchOp` | `users-update-method` | `true` (any case) → `patch`, any other value → `put` |
| `user-provision-on-update` | `users-create-on-update` | same |
| `delete-mode` | `users-removal` | same |
| `user-extension-mappings` | `users-extension-attributes` | same |
| `bulk-enabled` | `users-bulk-create` | same |
| `-Dscim.dispatch.bulkBatchSize` (a JVM property for the node) | `users-bulk-batch-size` (for each component) | same. A component without `users-bulk-batch-size` still uses the -D value, then 20 |

### Groups

| Old key | New key | Old value → new value |
| --- | --- | --- |
| `propagation-group` | `groups-enabled` | same |
| `group-filter` | `groups-name-regex` | same |
| `group-subgroup-of` | `groups-under` | same |
| `group-patchOp` | `groups-update-method` | `true` (any case) → `patch`, any other value → `put` |

### Failures during admin changes

| Old key | New key | Old value → new value |
| --- | --- | --- |
| `rollback-strategy` | `admin-on-failure` | `never` → `keep-change`, `always` → `undo-change`, `critical-only` → `undo-if-temporary`, any other value → `keep-change` |

### Sync

| Old key | New key | Old value → new value |
| --- | --- | --- |
| `sync-import` + `sync-import-action` | `sync-import-mode` | `sync-import=false` → `off`; `true` with `NOTHING` → `match-only`; `true` with `CREATE_LOCAL` → `create-local`; `true` with `DELETE_REMOTE` → `delete-remote`; `true` with no action or another action → `match-only` |
| `sync-refresh` | `sync-export` | same |
| `sync-page-size` | `sync-export-page-size` | same |
| `sync-page-max-seconds` | `sync-export-page-max-seconds` | same |
| `sync-on-error` | `sync-on-failure` | same |

### LDAP reconciler

| Old key | New key | Old value → new value |
| --- | --- | --- |
| `reconciler-enabled` | `ldap-reconciler-enabled` | same |
| `reconciler-interval-seconds` | `ldap-reconciler-interval-seconds` | same |
| `reconciler-stale-threshold-seconds` | `ldap-reconciler-stale-threshold-seconds` | same |

### Boolean values

For every boolean, any case of `true` (for example `TRUE` or `True`) is
true. Any other value is false. The new key stores `true` or `false`.

## What happens on upgrade

The plugin moves the keys in two places.

**At startup.** After Keycloak finishes its database migration, the
plugin checks each SCIM component in each realm. If a component has an
old key with no new key, or has no `users-enabled` or `groups-enabled`,
the plugin saves it once. The save writes the new keys and keeps the old
keys. It skips all save checks, so a component that a check would reject
is still moved. Each moved component logs one INFO line:

```text
Moved the setting keys of SCIM component <id>
```

If the move of a component fails, for example because two nodes move it
at the same time, the plugin logs a WARN and goes on. The next startup or
the next save moves it.

**On each save.** Each save from the admin console, the REST API,
Terraform, or a realm import applies the same rules:

- Only the old key is present: the plugin copies it to the new key.
- Only the new key is present: the plugin writes the old key to match.
- Both are present and one changed in this save: the changed one wins.
  The plugin writes the other one to match.
- Both changed and they differ: the new key wins.

After each save, both keys are present and have the same value. Nodes on
the old version read the old keys, so they see the same settings.

Each old key that the plugin copies to a new key logs one WARN:

```text
SCIM component <id>: old setting key <old key> is moved; use <new key>
```

The admin console and REST GET responses show only the new keys. The old
keys stay stored for one release.

## Default changes

### Send users and send groups

`users-enabled` and `groups-enabled` now default to on. Before, a
missing `propagation-user` or `propagation-group` meant off, but the
admin form showed on.

The plugin now always stores both values, so a later save never has to
guess:

| Component | `users-enabled` or `groups-enabled` missing |
| --- | --- |
| An existing component | stored as `false`, the old behavior |
| A new component or a realm import with at least one old key | stored as `false`, the old behavior |
| A new component or a realm import with only new keys | stored as `true`, the new default |

An update that leaves out a switch keeps the stored value.

Check each existing component after the upgrade. If it shows "Users:
send users" or "Groups: send groups" off, that is what it did before.
Turn it on if you want it on.

### Behavior fixes

In these cases the old behavior was an error, so there is nothing to
keep. The new behavior applies to existing components too.

| Setting | Before | Now |
| --- | --- | --- |
| No `auth-mode` (and no `auth-method`) | Each request failed with a `NullPointerException` | `none` |
| `sync-import=true` with no `sync-import-action` | Each remote resource with no local match failed. The import created and deleted nothing | `match-only` |
| Booleans | Some code read only the exact value `true`, other code read any case of `true` | Any case of `true` is true everywhere |

## Security fix: secrets are masked

Before this release, any admin who could read the realm's components
could read `auth-pass` and `oauth-client-secret` in clear text. The admin
REST GET response and a partial export returned them.

Now `auth-basic-password`, `auth-bearer-token`, and
`auth-oauth-client-secret` are secret settings. Keycloak shows them as
`**********` in admin REST GET responses and in a partial export. The old
keys `auth-pass` and `oauth-client-secret` are no longer declared, so
Keycloak leaves them out of these responses.

A full `kc.sh export` still writes all settings in clear text, as before.

If a secret was readable before the upgrade, think about changing it.

## New checks on save

Keycloak runs these checks on each save: the admin console, the REST
API, Terraform, and a realm import. A failed check stops the save with
HTTP 400 and names the key.

A new check runs only when its value changes in the save. So an old
stored value does not block a change to another field. On create and on
a realm import, every value is new, so every check runs.

| Check | Message names |
| --- | --- |
| `endpoint` is set, and is an absolute `http` or `https` URL with a host | `endpoint` |
| A list setting has one of its exact values, for example `sync-on-failure=stop`, not `STOP` | the key |
| `auth-method=basic` has `auth-basic-username` and `auth-basic-password` | the missing key |
| `auth-method=bearer` has `auth-bearer-token` | the missing key |
| `users-required-role`, when set, names a realm role that exists | `users-required-role` |
| `sync-export-page-max-seconds` is less than 300 | `sync-export-page-max-seconds` |
| `users-bulk-batch-size`, when set, is 1 or more and not larger than the node's `bulk-drain-size` | `users-bulk-batch-size` |
| On create, no secret setting is the literal `**********` | the secret key |
| `groups-patch-batch-size`, when set, is 1 or more (*) | `groups-patch-batch-size` |
| `groups-coalesce-seconds`, when set, is a whole number from 0 to 60 (*) | `groups-coalesce-seconds` |
| `groups-coalesce-seconds` above 0 needs `admin-on-failure=keep-change` (*) | `admin-on-failure` and `groups-coalesce-seconds` |
| `auth-method=oauth-client-credentials` has `auth-oauth-token-url` or `auth-oauth-issuer-url`. Each one that is set is an absolute `http` or `https` URL with a host (*) | the missing or bad key |

(*) This check runs on each save, not only when its value changes. A
stored value that it rejects blocks a change to any other field. Fix the
value in the same save.

The checks that existed before still run on each save, under the new key
names. For example, `auth-method=oauth-client-credentials` still needs
the client ID and the client secret.

**A realm import of an old file with no `endpoint` now fails.** Add
`endpoint` to the component in the file before you import it.

## Node settings

The settings for one node are now options of the Keycloak SPI
`events-listener`, provider `scim`. Before, JVM system properties set
them. The -D properties still work, with a WARN that names the new
option. When both are set, the option wins.

| Old -D property | New option | Default |
| --- | --- | --- |
| `scim.dispatch.threads` | `dispatch-threads` | `8` |
| `scim.dispatch.queueCapacity` | `dispatch-queue-capacity` | `256` |
| `scim.dispatch.blockWarnMs` | `dispatch-block-warn-seconds` (seconds, not milliseconds; the plugin rounds the old value up) | `10` |
| `scim.http.maxConcurrent` | `http-max-concurrent` | `32` |
| `scim.roles.refreshDelaySeconds` | `role-refresh-delay-seconds` | `60` |
| none | `bulk-drain-size` | `20`, or the -D `scim.dispatch.bulkBatchSize` when it is larger |
| none | `shutdown-drain-seconds` | `10` |
| `scim.dispatch.bulkBatchSize` | the component setting `users-bulk-batch-size` | `20` |

For example, `-Dscim.dispatch.threads=16` becomes one of these:

- `keycloak.conf`: `spi-events-listener-scim-dispatch-threads=16`
- Command line: `--spi-events-listener-scim-dispatch-threads=16`
- Environment: `KC_SPI_EVENTS_LISTENER_SCIM_DISPATCH_THREADS=16`

Keycloak 26.3 and later also accept
`spi-events-listener--scim--dispatch-threads` and
`KC_SPI_EVENTS_LISTENER__SCIM__DISPATCH_THREADS`.

A change needs a restart, not a rebuild. At startup, the plugin logs one
INFO line with each value and its source.

Two changes can stop a node that started before:

- A value that is not a whole number greater than zero now stops
  Keycloak at startup. Before, the plugin used the default in silence.
- A `bulk-drain-size` option larger than `dispatch-queue-capacity`
  stops Keycloak at startup.

See [Node settings](configuration.md#node-settings).

## Rolling upgrade

Do not edit SCIM components while a node on the old version runs.

A save on an old node changes only the old keys. The new keys keep their
values. Nodes on the new version then read the new keys, which are now
out of date. The next save on a new node puts the old key values into
the new keys again.

Finish the upgrade of all nodes first. Then edit components.

## Realm JSON, Terraform, and the REST API

After the upgrade, Keycloak ignores keys that the plugin does not
declare. This has these effects:

- **Create with old keys still works.** The plugin moves the old keys to
  the new keys on the save.
- **An update with an old key is ignored, with no error.** Keycloak
  keeps the stored value. For example, a Terraform change from
  `group-patchOp = "true"` to `"false"` does nothing.

So switch realm JSON, Terraform, and scripts to the new keys and values
**before** you change any value. Do the switch with no other change.
Then change values with the new keys.

To list the old keys in a realm JSON file, use `jq`:

```bash
jq -r '
  .components["org.keycloak.storage.UserStorageProvider"][]?
  | select(.providerId == "scim")
  | .name as $name
  | .config | keys[]
  | select(IN("auth-mode", "auth-user", "auth-pass", "oauth-token-endpoint",
      "oauth-client-id", "oauth-client-secret", "oauth-scope",
      "propagation-user", "propagation-role", "username-source",
      "user-patchOp", "user-provision-on-update", "delete-mode",
      "user-extension-mappings", "bulk-enabled", "propagation-group",
      "group-filter", "group-subgroup-of", "group-patchOp",
      "rollback-strategy", "sync-import", "sync-import-action",
      "sync-refresh", "sync-page-size", "sync-page-max-seconds",
      "sync-on-error", "reconciler-enabled", "reconciler-interval-seconds",
      "reconciler-stale-threshold-seconds"))
  | "\($name): \(.)"' realm.json
```

## Removal of the old keys

3.0 removed the old keys and the code that moves them. The plugin does
not read an old key. A create or an import with old keys loses those
settings. Switch to the new keys before you upgrade to 3.0.
