# Changed-users sync with a body-hash skip

**Status:** approved design
**Date:** 2026-12-18

## Problem

Some changes to a user fire no event that the plugin can catch. Examples:

- a workflow step that sets an attribute or disables the user,
- an attribute set by another provider,
- a change on Keycloak 26.0 to 26.3, where internal events do not name the
  user.

Today the only safety net is a periodic sync with `sync-refresh=true`. It
sends every enabled user, every time. At 5,000 users it takes about 10
seconds and sends 5,000 PUTs (see `docs/performance.md`). So operators run
it once a day, and an unsent change can wait up to a day.

The refresh has a second gap. It reads only enabled users
(`u.enabled = true` in `RefreshPageStep`). A user that is disabled without
an event is never sent with `active: false`, not even by the daily sync.

The role refresh already solves the cost problem for mapped users. It
compares a hash of each user's SCIM body with the hash of the last body
sent, and sends only the users that changed. With no change, it reads
5,000 users in about 4.4 seconds and sends nothing.

## Decision

1. Keycloak has two periodic sync types for a user storage component:
   *full sync* (`sync`) and *changed users sync* (`syncSince`). Today the
   plugin runs the same full sync for both. The changed users sync will
   instead run a **changed sync**: the user refresh with the hash skip.
   - The full sync does not change. It sends every user and stores each
     hash. It still repairs changes that someone made directly on the
     SCIM server. Run it once a day.
   - The changed sync sends a mapped user only when its hash changed. It
     creates unmapped enabled users, as the full sync does. Run it often,
     for example every 15 minutes.
   - No new setting. The operator sets the two periods under *User
     Federation → Periodic Sync*, as for any user storage component.
2. Both refreshes also read **disabled users that have a mapping**, and
   send them with `active: false`. With the hash skip, the changed sync
   sends a disabled user once.
3. A user create in the sync path stores the hash of the body it sent.
   Then the next changed sync does not send a new user again.

## Non-goals

- No change to event handling, the role refresh, or the import stage.
- No hash for groups.
- No use of the `lastSync` date. The hash tells which users changed; a
  date cannot see a change that did not touch the user row.

## Design

### Three refresh modes

`ScimClient.refreshOne` takes `boolean roleRefresh` today. It becomes an
enum with three values:

| Mode | Unmapped enabled user | Mapped user, same hash | Mapped user, new hash |
| --- | --- | --- | --- |
| `FULL` (full sync) | create | send | send |
| `CHANGED` (changed sync) | create | skip | send |
| `ROLE` (role refresh) | skip | skip | send |

`RefreshPageStep` and `ScimSync.refreshUsers` pass the mode through, in
place of the boolean.

### Stages of the changed sync

The full sync runs four stages: user import, user refresh, group import,
and group refresh (see `ScimSync.runStages`). The changed sync runs only the user refresh:

- The import stage reads every remote user and group. That cost does not
  shrink with a hash, so the full sync keeps it.
- With `group-patchOp=true` (the default), a group refresh sends only the
  name and the external id. Admin events already send these changes, and
  the membership events send memberships on Keycloak 26.4+.

The changed sync takes the same lease as the other runs. If another run
holds the lease, the changed sync is skipped, as a full sync is today.

The changed sync runs only when `sync-refresh=true`. With
`sync-refresh=false`, `syncSince` does nothing and logs it, as `sync` does
when both stages are off.

### Disabled users with a mapping

The page query today:

```
where u.realmId = :realmId
  and u.enabled = true
  and u.serviceAccountClientLink is null
```

It becomes:

```
where u.realmId = :realmId
  and u.serviceAccountClientLink is null
  and (u.enabled = true
       or exists (select 1 from ScimResource r
                  where r.id = u.id and r.realmId = :realmId
                    and r.componentId = :componentId and r.type = 'User'))
```

A disabled user with no mapping is still skipped, so a refresh never
creates a disabled user. A deactivated mapping (`delete-mode=deactivate`)
is still skipped in `refreshOne`.

This changes the full sync and the role refresh too: they send disabled
mapped users. An admin disable already sends `active: false`, so the
result is the same state that the events give.

The query needs an index check. The primary key of `SCIM_RESOURCE` is
`(ID, REALM_ID, TYPE, COMPONENT_ID, EXTERNAL_ID)`. The `exists` binds the
first four columns, so it can read that key. The test plan measures it.

### Hash at create

`refreshOne` creates a user in the page transaction, and the new mapping
row is not committed yet. `writeBodyHash` runs in its own transaction, so
it cannot see that row. Instead, `refreshOne` sets the hash on the new row
directly, before the page commits. The event paths do not change; a user
that an event creates still gets its hash at the next send.

### Cluster and load

- Keycloak runs each periodic sync on one node at a time. The lease also
  stops two runs of one component on two nodes.
- Memory stays bounded: the changed sync uses the same pages
  (`sync-page-size`, `sync-page-max-seconds`) as the full sync.
- Worst case: when most users changed (for example after a change to
  `user-extension-mappings`, which changes every body), the changed sync
  costs the same as a full sync. It cannot cost more.
- An upgrade that changes the body format changes every hash. The first
  changed sync after the upgrade sends every mapped user once.

## Configuration and docs

- `docs/configuration.md`, *Periodic sync and role refresh*: describe the
  two sync types, and recommend a daily full sync and a changed sync every
  15 minutes.
- Document that both refreshes now send disabled mapped users.
- `docs/performance.md`: add a row for a changed sync with no change.

## Testing

### Unit

- `refreshOne` in each mode: the table above, row by row.
- A create in `FULL` and `CHANGED` stores the hash on the new row.
- `syncSince` with `sync-refresh=false` does nothing.

### Integration (WireMock)

- A changed sync with no change sends no PUT. A changed sync after an
  attribute change that fires no event sends one PUT.
- A user disabled without an event: the next changed sync sends
  `active: false` once, and the one after that sends nothing.
- A new local user: the changed sync creates it, and the next changed sync
  sends nothing.
- A full sync still sends every user.

### Measurement

`RoleRefreshPerfTest`-style run of a changed sync with no change, at 1,000
and 5,000 users, with and without the new `exists` clause.

## Decisions on review

1. **Disabled users in all three modes.** The full sync, the changed sync,
   and the role refresh all send disabled mapped users. One rule for all.
2. **No group stage in the changed sync, for now.** A deployment with
   `group-patchOp=false` that needs it can ask for it later.

## Alternatives considered

- **A new setting, `sync-refresh-mode=full|changed`.** It works, but it
  gives one component one mode, so the operator loses the daily full
  repair. Keycloak's two sync types already give both.
- **Use `lastSync` and the user's created timestamp.** Keycloak stores no
  modified time on a user, so this cannot find changed users.
- **Make the full sync skip unchanged users.** It would stop repairing
  changes made on the SCIM server.
