# Upgrading from 1.9

Version 1.10 sends more Keycloak changes to the SCIM server: changes that
happen inside Keycloak, without an admin event. It also changes what the
*changed users sync* does. Read this page before you upgrade from 1.9.
If you upgrade from 1.8.0 or earlier, read
[Upgrading from 1.8](upgrading-from-1.8.md) first. If you upgrade to a
version 2.0 or later, also read
[Upgrading the SCIM setting keys](upgrading-config-keys.md).

## Before you upgrade

1. Find the *Periodic Sync* settings of each SCIM provider component, under
   *User Federation*. If *Changed users sync* is on, its behavior changes.
   See [The changed users sync](#the-changed-users-sync).
2. Find out which Keycloak version you run. Some new events need Keycloak
   26.4 or 26.6. See [Events by Keycloak version](#events-by-keycloak-version).
3. If a component uses `delete-mode=delete` (now `users-removal`) or a
   `rollback-strategy` other than `never` (now `admin-on-failure` other
   than `keep-change`), read [More deletes reach the SCIM server](#more-deletes-reach-the-scim-server).

## After you upgrade

1. Set two periodic syncs for each SCIM provider component, with
   `sync-export=true` (`sync-refresh=true` in 1.11 and earlier):
   - *Full sync* once a day. It sends every user, and repairs changes that
     someone made directly on the SCIM server.
   - *Changed users sync* every 15 minutes. It sends only new users and
     users whose SCIM body changed.

   See [Periodic sync and role refresh](configuration.md#periodic-sync-and-role-refresh).
2. Expect more requests than usual for a short time. See
   [The first sends after the upgrade](#the-first-sends-after-the-upgrade).

## Changes in behavior

### The changed users sync

In 1.9 and earlier, Keycloak's *Changed users sync* ran the same full sync
as *Full sync*. In 1.10 it runs only the user refresh, and skips each
mapped user whose SCIM body did not change since the last send:

- It still creates new eligible users.
- It does not run the import stage or the group stage.
- It does not repair changes made directly on the SCIM server. Keep a
  daily *Full sync* for that.

If you used *Changed users sync* as your only periodic sync, turn on
*Full sync* too.

### Disabled users get `active: false`

In 1.9 and earlier, a sync read only enabled users. A user that was
disabled without an admin event, for example by a workflow step, never got
`active: false` on the SCIM server.

In 1.10, every sync and every role refresh also reads the disabled users
that have a mapping, and sends them with `active: false`. A disabled user
with no mapping is still never created.

The first sync after the upgrade can send a batch of such users at once.

### More deletes reach the SCIM server

In 1.9 and earlier, the plugin sent a user delete only for the admin API
and for account self-deletion. In 1.10 it also sends the delete for:

- a workflow `delete-user` step,
- a partial import that overwrites a user,
- removal of a managed organization member,
- Keycloak's removal of an LDAP user whose entry is gone (*Remove invalid
  users*, on by default).

The delete follows the component's
[`delete-mode`](configuration.md#when-a-user-is-removed) (now
`users-removal`). With `delete-mode=delete`, these are hard deletes on the
SCIM server.

The delete goes out inside the delete's transaction. With a
[`rollback-strategy`](configuration.md#failures-during-admin-changes)
(now `admin-on-failure`) other than `never`, a failed SCIM delete can
now also stop these deletes in Keycloak, for example a workflow step or
the removal of an invalid LDAP user. Keycloak tries the removal of an
invalid LDAP user again at the next read of that user.

### Events by Keycloak version

These changes now reach the SCIM server soon after they happen, without a
sync:

| Change | Keycloak version |
| --- | --- |
| A user created by an identity provider's first login | All supported |
| A user changed by an identity provider at login | All supported |
| A user delete from any of the paths above | All supported |
| A group membership changed inside Keycloak, for example by an identity provider mapper | 26.4 and later |
| A direct role grant or revoke without an admin event | 26.4 and later |
| A workflow step on a user | 26.6 and later |

On an older version, the plugin logs one line at startup for each event
type it cannot use. Those changes wait for the next sync. See
[scim event listener](configuration.md#scim-event-listener).

These events need the `scim` event listener in the realm, as the admin
events do.

### The first sends after the upgrade

The plugin stores a hash of the last SCIM body it sent for each user. Many
users have no stored hash after the upgrade, because 1.9 stored it only
after a sync or a role refresh. The first time such a user is checked, the
plugin sends it once and stores the hash:

- the first *Changed users sync* sends each mapped user that has no hash,
- the first brokered login, role change, or workflow step of a user sends
  that user once.

After that, an unchanged user sends nothing.

### Admin requests give up sooner on a failing SCIM server

Admin and account events send inside the person's request. In 1.9 they
used the background retry budget: 10 attempts and 30-second timeouts. In
1.10 they use 3 attempts, short backoff, a 3-second connect timeout, and a
10-second read timeout. A server that answers 503 now costs an admin about
1.3 seconds instead of about 37. A server that does not answer costs up to
about 30 seconds (3 attempts of 10 seconds) instead of several minutes.
With a `rollback-strategy` other than `never`, the change fails sooner too.
