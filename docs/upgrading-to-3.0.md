# Upgrading to 3.0

Version 3.0 has breaking changes. Read this page before you upgrade from
2.x. It lists each change and what you must do. The details are in the
linked pages.

If you upgrade from 1.11 or earlier, read
[Upgrading to 2.0](upgrading-to-2.0.md) first.

## Before you upgrade

1. **Find the components that undo admin changes.** Look for
   `admin-on-failure` with `undo-change` or `undo-if-temporary` in realm
   JSON, Terraform, and scripts. 3.0 removed the setting. See
   [admin-on-failure is removed](#admin-on-failure-is-removed).
2. **Find the scripts that read the SCIM server right after an admin
   call.** The admin call now returns before the SCIM server has the
   change. See [Admin changes are sent after the commit](#admin-changes-are-sent-after-the-commit).
3. **Upgrade all nodes together.** A 2.x node sends admin changes inside
   the request, and a 3.0 node writes them to the outbox. With both
   versions on one database, the two paths can send one user in the
   wrong order.

## After you upgrade

1. Check the Keycloak log for a `WARN` that names a SCIM component and
   `admin-on-failure`. Each such component asked for an undo. Remove the
   key from your realm JSON and Terraform.

## The outbox

The first start of 3.0 adds the table `SCIM_OUTBOX`, its sequence, and
two columns on `SCIM_SYNC_LEASE`. Keycloak's Liquibase runs the change
on its own. On PostgreSQL, the change also sets the autovacuum of the
table. See [The outbox](configuration.md#the-outbox).

## Admin changes are sent after the commit

In 2.x, an admin or account change sent its SCIM request inside the
person's request, before the commit. In 3.0, the change goes into the
outbox in its transaction, and the outbox sends it after the commit.

- The admin call returns before the SCIM server has the change. On the
  node that holds the outbox lease of the component, the commit wakes
  the sender at once. On another node, the sender looks within 5 s.
- A failed send does not fail the admin call. The outbox tries again.
- A script that must know the SCIM result of one user or group can call
  [Send now](configuration.md#send-one-user-or-group-now). It sends at
  once and returns the mapping.

## admin-on-failure is removed

The setting could undo a Keycloak change when its send failed. A send
after the commit cannot undo the commit, so 3.0 removed the setting. The
plugin always keeps the Keycloak change.

- A stored `admin-on-failure` or `rollback-strategy` is ignored. At
  startup, the plugin logs one `WARN` for each component that asked for
  an undo.
- The save no longer rejects `users-bulk-create` or
  `groups-coalesce-seconds` together with an undo value.
- If the SCIM server must never miss a change, watch the outbox rows
  that wait. See [The outbox](configuration.md#the-outbox).
