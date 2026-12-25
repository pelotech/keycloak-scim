# Missing user mapping recovery

**Default off, per SCIM destination.** Enable `users-create-on-update` to
let an eligible user update create a remote account when its local mapping
is missing. Check the destination for an existing account before enabling
this option. A missing mapping alone cannot tell you whether the account exists.

For bulk provisioning, use [SCIM refresh](#ldap-imports-and-scim-refresh).
Even a manually triggered LDAP full sync skips recovery for re-imported users.

## Why a mapping can be missing

The plugin stores a mapping between a Keycloak user and the remote SCIM
resource ID for each destination. A user can exist in Keycloak without that
mapping whenever an update arrives before successful provisioning has
established it, or after the mapping has been lost. This can happen during
ordinary operation as well as a migration:

- **Users predate SCIM provisioning.** When migrating from non-SCIM
  provisioning to SCIM, existing Keycloak users do not automatically have
  mappings. Some may also have existing downstream accounts that need
  reconciliation rather than creation.
- **Initial provisioning fails.** Under the default `admin-on-failure=keep-change`,
  the plugin does not request rollback when the SCIM create fails. A rejected request,
  exhausted retries, or an invalid response can leave the user without a
  mapping. The remote user may already exist if creation succeeded but the
  response was lost or the local mapping could not be persisted.
- **A destination is added or enabled later.** Users that already exist can
  have no mapping for that destination until a refresh or an eligible user
  event provisions them. A mapping for another destination does not apply.
- **A user becomes eligible later.** Removing `scim-skip` or granting the
  configured propagation role can make a previously excluded user eligible.
  If that user was never provisioned to the destination, there is no mapping
  for the next update to use.
- **A disabled user was skipped by refresh.** Refresh never creates a
  disabled user. A user skipped during initial refresh can therefore still
  be unmapped when later enabled. An eligible edit while the user remains disabled can
  also encounter this condition.
- **Mapping data is lost or restored inconsistently.** The Keycloak mapping
  store and remote SCIM resources can become inconsistent after data loss or
  an incomplete restore. The remote user may still exist even though the
  plugin no longer knows its ID.

With recovery off, repeated edits, including enabling the user, cannot
repair a missing mapping. Check the [limits on repeated creates](#recovery-behavior-and-limits)
before opting in.

## Enable recovery for a destination

In the Admin Console, open *User Federation → your SCIM provider* and enable
**Users: create a missing user on update**. The component configuration key is
`users-create-on-update` (boolean, default `false`). For admin REST or realm
configuration, its entry in the component's `config` object is:

```json
{
  "users-create-on-update": ["true"]
}
```

Set this separately for each destination. With the setting absent or `false`,
an eligible unmapped user update raises `InconsistentScimMappingException`
under the configured failure policy and sends no provisioning request.
Enable it only after reviewing the receiver's uniqueness, repeated-create,
and account-provisioning side effects. It does not verify that an existing
remote account belongs to the incoming identity.

No mapping migration is required. To stop future recovery attempts, set
the value to `false` or remove the key. This leaves existing accounts and
mappings in place.

## Which operations can provision a user?

The tables below assume the destination is enabled and the user is eligible
for propagation. The `scim` event listener must be enabled for interactive
events. Each destination uses its own mapping and settings. **Same** means
the behavior in the column immediately to the left.

### User updates

| Operation | Off or absent | On |
| --- | --- | --- |
| Ordinary user creation, `VERIFY_EMAIL`, or an identity provider's first login (`REGISTER` from the broker) | Use the normal create path | Same |
| Admin edits an unmapped user | Missing-mapping error | Attempt `POST /Users` |
| Admin enables an unmapped user | Missing-mapping error | Attempt creation with `active: true` |
| Admin edits an unmapped user who remains disabled | Missing-mapping error | Attempt creation with `active: false` |
| Account emits `UPDATE_PROFILE` or `UPDATE_EMAIL` for an unmapped user | Missing-mapping error | Attempt creation |
| Direct realm or client role grant or removal triggers an unmapped user update | Missing-mapping error | Attempt creation |
| Login through an identity provider | Update a mapped user only if its SCIM body changed; never create | Same |
| Mapped user update | Update the mapped ID by PUT or PATCH | Same |
| Mapped replacement returns HTTP 404 | Attempt to recreate the remote resource | Same |
| User propagation disabled, `scim-skip=true`, or required propagation role absent | Skip user propagation | Same |
| User deletion | Follow the configured [deprovisioning mode](configuration.md#when-a-user-is-removed) | Same |

Recovery sends the current profile, effective SCIM roles and configured
extensions. A successful create must return a nonblank remote ID. The plugin
saves that ID for later updates without requiring optional profile fields
or replacing locally prepared values. User PATCH omits roles. Keep
`users-update-method=put` if later updates must propagate role changes.

### LDAP imports and SCIM refresh

| Operation | Off or absent | On |
| --- | --- | --- |
| First LDAP import, including a first login or a sync that discovers a new user | Normal creation, possibly through the bulk lane | Same |
| Unmapped LDAP re-import during manual full sync | No recovery POST | Same |
| Unmapped LDAP re-import during scheduled full sync | No recovery POST | Same |
| Unmapped LDAP re-import during changed-users sync | No recovery POST | Same |
| Lazy LDAP re-import of an unmapped user | No recovery POST | Same |
| LDAP re-import with a mapping | Update the mapped resource | Same |
| Manual or scheduled SCIM provider sync with `sync-export=true` | Provision eligible unmapped users and update mapped users | Same |
| Scheduled *changed users sync* with `sync-export=true` | Provision eligible unmapped users; update mapped users only if their SCIM body changed | Same |
| Background role refresh | Skip unmapped users | Same |

An LDAP re-import can log a missing-mapping error. Repeating the LDAP
sync will not retry creation of that user, even if the user is disabled.
An eligible interactive edit of the same LDAP-backed user follows the user
update rules above.

To provision existing users in bulk, enable `sync-export` on the **SCIM
provider** and run its sync. For outbound-only operation leave `sync-import-mode`
off. Refresh scans eligible local users across the realm, including those
already imported from LDAP. It skips disabled users with no mapping,
service accounts, and mappings retained after deactivation. A disabled user
with a mapping is sent with `active: false`. It can overwrite downstream edits.
Review [sync settings](configuration.md#sync) and the destination's
duplicate handling before running it.

### Group membership

A role-bearing group grants a role marked `scim="true"`, directly, through
a parent group or through a composite. These rules cover admin membership
events. LDAP membership changes use a [separate reconciliation path](ldap-federation-support.md#membership-addremove-diff).

| Operation | Off or absent | On |
| --- | --- | --- |
| Add an unmapped user to a role-bearing group | Missing-mapping error on user update, no user creation | Attempt user creation before writing membership |
| Add an unmapped user to a plain group | No user creation | Same |
| Remove an unmapped user from a group | No recovery. A required user update raises a missing-mapping error | Same |
| Add a mapped user to a role-bearing group | Update the user before writing membership | Same |
| Add a mapped user to a plain group | Write membership only | Same |
| Remove a mapped user from a group | Write membership first, then update the user if roles can change | Same |
| `users-enabled=false` | No user provisioning | Same |
| `groups-enabled=false` | No membership write | Same |

On an addition that requires a user update, the new remote ID is available
to the group PATCH or the full group PUT. If the listener cannot resolve
the group, it still requests a user update as a precaution. Removals never
use missing-mapping recovery. Direct role removals are separate user events.

A membership PATCH requires both mappings at that destination. If recovery
fails or a mapping is missing, the plugin cannot add that member. A full
group PUT can omit unmapped members. Verify membership separately after
repairing a mapping. With `groups-update-method=patch`, a normal group refresh
updates group attributes only and does not replay missed membership changes.
Federated membership propagation requires `groups-update-method=patch`.

## Mapping integrity and lookup failures

The plugin looks up the Keycloak ID within the realm, destination and
resource type. Only a confirmed absence allows recovery. The table covers
the mapping lookup during a replace, including LDAP and group updates in
the ineligible column.

| Lookup result | Recovery off or ineligible | Recovery on and eligible |
| --- | --- | --- |
| One mapping | Update that remote ID | Same |
| No mapping | Raise `InconsistentScimMappingException` | Recheck before provisioning |
| Multiple mappings | Log and return false without requesting rollback | Permanent mapping failure |
| Recognized temporary database failure | Log and return false without requesting rollback | Transient propagation failure |
| Other database lookup error | Log and return false without requesting rollback | Permanent mapping failure |

If the recheck finds one mapping, the plugin uses it for the update.
Duplicate rows or a failed lookup never authorize a POST. Recognized
transient failures include query and lock timeouts, optimistic or pessimistic
lock failures and temporary JDBC connection failures. Classification also
applies during the recheck and when saving a recovered mapping. A save
failure can occur **after** the remote account was created.

Ordinary creates with multiple mappings log a warning and skip the write
under either setting. They do not request rollback, even under `always`.
Only a single deactivated mapping can be reactivated. A SCIM refresh counts
a create that pushed nothing as failed and follows `sync-on-failure`.

## Interactive rollback

The plugin applies the destination's `admin-on-failure` to classified
failures on synchronous events. **Same** refers to the column immediately
to the left. The default is `keep-change`.

| Result | `keep-change` | `undo-if-temporary` | `undo-change` |
| --- | --- | --- | --- |
| Successful recovery | No SCIM rollback | Same | Same |
| Missing mapping when recovery is off or disallowed | No SCIM rollback | Same | Rollback |
| HTTP 409 uniqueness conflict that the plugin does not adopt | No SCIM rollback | Same | Rollback |
| Permanent mapping failure or invalid successful create response | No SCIM rollback | Same | Rollback |
| Transient database failure during recovery | No SCIM rollback | Rollback | Same |
| HTTP 429 or 5xx from the destination | No SCIM rollback | Rollback | Same |
| Transport failure | No SCIM rollback | Rollback | Same |

The database or transaction manager can independently require rollback.
LDAP imports run their SCIM work after commit. Batch sync uses
`sync-on-failure`. See [interactive failure handling](configuration.md#failures-during-admin-changes)
for endpoint responses and multi-destination risks.

## Upgrade impact even with recovery off

- **Admin updates.** When policy requires rollback, the plugin now vetoes
  an explicit commit during transaction preparation. Admin user updates
  that previously persisted despite `undo-change` or `undo-if-temporary` can now
  return HTTP 400 and roll back.
- **Create responses.** The shared create path rejects a successful response
  with no resource or a blank or missing ID. Check that the SCIM server
  returns an ID even when it omits optional fields.
- **Duplicate mappings.** Ordinary creates skip ambiguous mappings even
  when the first row is marked deactivated.
- **Membership ordering.** When adding a member requires a user update,
  that update now precedes the group write even for mapped users.

## Recovery behavior and limits

A repeated POST can create a duplicate. Recovery uses the existing
authentication and create retry limits. It cannot guarantee exactly-once
creation. On HTTP 409, the plugin can adopt the existing server user; see
[When a create gets 409](configuration.md#when-a-create-gets-409). A 409
that it does not adopt remains a failure. The plugin does not retry that
conflict, adopt an account by email, or save a mapping from a rejected
response.

If a response is lost, a mapping save fails, or Keycloak rolls back after
a successful POST, the remote account can survive without a local mapping.
A failure at another destination can cause the same outcome.

1. Check the plugin logs for `SCIM mapping recovery` and identify the realm,
   component and user IDs. For lookup failures, also check for
   `cannot read SCIM mapping` or a database exception.
2. Check the destination's records before repeating the edit or running a
   refresh. Confirm which remote identity belongs to this user and resolve
   duplicate or orphaned records using the destination's reconciliation
   procedure.
3. Verify the mapping and any expected group membership independently.
   A successful user create alone does not confirm the group write.
