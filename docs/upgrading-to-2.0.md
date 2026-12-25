# Upgrading to 2.0

Version 2.0 has breaking changes. Read this page before you upgrade from
1.11 or earlier. It lists each change and what you must do. The details
are in the linked pages.

If you upgrade from 1.9 or earlier, read
[Upgrading from 1.9](upgrading-from-1.9.md) first. If you upgrade from
1.8.0 or earlier, read [Upgrading from 1.8](upgrading-from-1.8.md) first.

## Before you upgrade

1. **Upgrade Keycloak to 26.5 or later.** Plugin 2.0 does not start on
   an older Keycloak. On Keycloak 26.0 to 26.4, stay on plugin 1.11.x.
   See [Keycloak version](#keycloak-version).
2. **Change realm JSON, Terraform, and scripts to the new setting keys.**
   The plugin moves stored components on its own, but not your files.
   See [Setting keys](#setting-keys).
3. **Change each caller of the reconcile route.** The old route now gives
   `410 Gone`. See [Reconcile route](#reconcile-route).
4. **Change your metrics scrape.** The plugin's metrics moved to
   Keycloak's `/metrics`. See [Metrics](#metrics).
5. **Upgrade all nodes together.** Do not edit SCIM components while a
   node on the old version runs. See
   [Rolling upgrade](upgrading-config-keys.md#rolling-upgrade).

## After you upgrade

1. Expect the first *Changed users sync* to send every group once. See
   [Groups in the changed users sync](#groups-in-the-changed-users-sync).
2. Check the new defaults. See [New defaults](#new-defaults).
3. Look at the new features. Each is off by default. See
   [New features](#new-features).

## Breaking changes

### Keycloak version

Plugin 2.0 needs Keycloak 26.5 or later. The plugin supports the latest
Keycloak minor version and the three before it: 26.5 to 26.8 today. When
Keycloak ships a new minor version, a minor plugin release raises the
oldest supported version. The release notes say so.

See [Supported Keycloak versions](configuration.md#supported-keycloak-versions).

### Setting keys

Each setting key of the SCIM provider component now starts with its
area, for example `users-` or `groups-`. Some values changed too, for
example `auth-mode=BEARER` is now `auth-method=bearer`.

- At startup, the plugin copies the old keys of each stored component to
  the new keys.
- After the upgrade, an update that uses an old key is ignored. Change
  realm JSON, Terraform, and scripts before you change any value.
- Some settings have new checks on save. A realm import of an old file
  with no `endpoint` now fails.
- The node settings are now Keycloak options, for example
  `spi-events-listener-scim-dispatch-threads=16`. The old `-D` properties
  still work, with a WARN.

See [Upgrading the SCIM setting keys](upgrading-config-keys.md) for the
full tables.

### Reconcile route

The reconcile route moved to Keycloak's admin API.

| | 1.x | 2.0 |
| --- | --- | --- |
| Route | `POST /realms/{realm}/scim-reconcile/{componentId}` | `POST /admin/realms/{realm}/scim/components/{componentId}/reconcile` |
| Query | `thresholdHours` | `staleThresholdSeconds` |
| Access | `manage-users` on the realm | `manage-users` on the realm, checked by Keycloak's admin API (fine-grained admin permissions apply) |

- The response body has new fields: `usersRemoved`, `usersRemoval`,
  `groupsRemoved`, and `staleThresholdSeconds`.
- Each request to the old route gets `410 Gone`, with a body that names
  the new route.
- On Keycloak 26.8.2 and later, the caller's token must have the
  `kc-admin-api` scope. Add that client scope to your client as a
  default scope.

See [Reconcile endpoint](configuration.md#reconcile-endpoint).

### Metrics

The `GET .../scim-reconcile/.../metrics` and `POST .../metrics/reset`
routes are gone. The plugin now registers its meters with Keycloak's
Micrometer registry.

- Start Keycloak with `metrics-enabled=true`.
- Scrape `/metrics` on the management port (9000 by default) of each
  node.
- The main series is `keycloak_scim_requests_seconds`, with the tags
  `realm`, `component`, `resource`, `operation`, and `outcome`.

See [Metrics](configuration.md#metrics) for every series and example
queries.

### Groups in the changed users sync

In 1.x, the *Changed users sync* sent no groups. In 2.0 it also sends
each new group and each group whose name or members changed. Both syncs
send each group with its full member list.

- The first changed users sync after the upgrade sends every group once,
  because no group has a body hash yet. Plan for this load.
- To keep the 1.x behavior, set `sync-export-changed-groups=false`.

See [Periodic sync and role refresh](configuration.md#periodic-sync-and-role-refresh).

## New defaults

These defaults change behavior without a change to your settings.

| Setting | Default | What changes |
| --- | --- | --- |
| `shutdown-drain-seconds` (node option) | `10` | A stopping node waits up to 10 seconds for its SCIM queues to empty. Set `0` to turn it off. Keep it well below the time Kubernetes gives a pod to stop (30 seconds by default). See [Node settings](configuration.md#node-settings). |
| `users-adopt-on-conflict` | `external-id` | When a user create gets HTTP `409`, the plugin looks up the server user whose `externalId` is the Keycloak user ID, and links to it. In 1.x the create failed. Set `off` to keep the 1.x behavior. See [When a create gets 409](configuration.md#when-a-create-gets-409). |
| `groups-adopt-on-conflict` | `external-id` | When a group create gets HTTP `409`, the plugin looks up the server group whose `externalId` is the Keycloak group ID, links to it, and sends the group with all its members. In 1.x the create failed. Set `off` to keep the 1.x behavior. See [When a create gets 409](configuration.md#when-a-create-gets-409). |
| HTTP `501` | not retried | A `501` from the SCIM server is no longer retried, and it is not a temporary failure for `admin-on-failure=undo-if-temporary`. |

## New features

Each feature is off by default, or changes nothing until you set it.

- **Vault references** in the secret settings. See
  [Vault references](configuration.md#vault-references).
- **OAuth discovery and `client_secret_post`**: `auth-oauth-issuer-url`
  and `auth-oauth-client-auth`. See
  [OAuth 2.0 client credentials](configuration.md#oauth-20-client-credentials).
- **Collected membership changes**: `groups-coalesce-seconds` sends many
  changes to one group in one request. See
  [Collected membership changes](configuration.md#collected-membership-changes).
- **Bulk replaces**: `users-bulk-replace` sends the user replaces of a
  sync in `/Bulk` requests. The plugin reads the server's
  `/ServiceProviderConfig` to learn if the server supports `/Bulk`. See
  [Bulk replaces](configuration.md#bulk-replaces).

For every change, see [`CHANGELOG.md`](../CHANGELOG.md).
