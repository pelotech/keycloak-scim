# Role and workflow events

**Status:** approved design
**Date:** 2026-12-18

## Problem

Some changes to a user reach the SCIM server only at the next sync:

- **A direct role grant or revoke without an admin event.** Examples: a
  workflow `grant-role` or `revoke-role` step, or another provider that
  calls `UserModel.grantRole`. The user's SCIM `roles` change, but no event
  that the plugin handles fires.
- **A workflow step that changes the user without any event.** The
  `set-user-attribute`, `remove-user-attribute`, and `disable-user` steps
  call `setAttribute`, `removeAttribute`, and `setEnabled`. These fire
  nothing.

The changed users sync (#91) sends these changes, but only at its next
run, for example 15 minutes later.

Keycloak has internal events for both cases, but only on newer versions:

| Event | First version | Fires |
| --- | --- | --- |
| `RoleModel.RoleGrantedEvent`, `RoleRevokedEvent` | 26.4 | In the JPA `UserAdapter.grantRole` and `deleteRoleMapping`: a direct role mapping of one user |
| `WorkflowProviderEvent.WorkflowStepExecutedEvent` | 26.6 | After a workflow step's transaction commits |

The plugin compiles against Keycloak 26.0.8 and must keep loading there.
The earlier decision was: support 26.0.8, and add these events behind a
runtime check later (option b). This is that work.

## Decision

1. **Role events.** On Keycloak 26.4+, a `RoleGrantedEvent` or
   `RoleRevokedEvent` records the user in `PendingChanges` with the mode
   `IF_CHANGED`. After the commit, the plugin sends the user only if its
   SCIM body changed. Most role changes do not touch a `scim="true"` role,
   and the hash skip makes them cost no request.
2. **Workflow steps.** On Keycloak 26.6+, a `WorkflowStepExecutedEvent` on
   a user resource sends the user with the hash skip at once, on the worker
   pool. The step's transaction has already committed. Steps that fire
   their own events are skipped: `join-group`, `leave-group`, `grant-role`,
   `revoke-role`, and `delete-user`.
3. **Admin paths mark what they sent.** Every synchronous user send in the
   admin and account paths calls `PendingChanges.userSent`. Without this,
   an admin role mapping, or the default roles that Keycloak grants when it
   creates a user, would send the user a second time after the commit.
4. **Check the mapping before the apply.** `replaceIfChanged` reads the
   mapping row first, and applies the user model only when the row exists.
   The apply reads all roles and groups, and most recorded users in a bulk
   create have no mapping yet.

## Non-goals

- No create from these events. An unmapped user is skipped. If a role
  grant makes a user eligible (for example the `propagation-role`), the
  changed users sync or the next admin edit creates the user.
- No change to group role grants. Those already request a role refresh.
- No new setting.

## Design

### Runtime lookup

`ScimInternalEvents` already finds `getUser` on the membership events by
reflection. The same pattern looks up, once, at class load:

- `org.keycloak.models.RoleModel$RoleGrantedEvent` and
  `$RoleRevokedEvent`, with `getUser()`, `getRealm()`, and
  `getKeycloakSession()`.
- `org.keycloak.models.workflow.WorkflowProviderEvent$WorkflowStepExecutedEvent`,
  with `getResourceType()`, `getResourceId()`, `getStepProviderId()`,
  `getRealm()`, and `getKeycloakSession()`.

A missing class or method turns that handler off. The factory logs one INFO
line per turned-off handler, as it does for the membership events.

`onEvent` tests `type.isInstance(event)` and calls the methods by
reflection. The lookup runs once; each event costs one `isInstance` call
for each event type.

### Role events

```
onRoleChange(session, realm, user):
    skip if user is null, realm is null, or the realm does not use "scim"
    PendingChanges.roleChanged(session, realm, user.getId())
```

`PendingChanges.roleChanged` merges `IF_CHANGED`, like `brokeredLogin`. It
does not record a user that this session already sent (the `sent` set). A
stronger mode from a membership change in the same transaction still wins.

`getRealm()` reads the session context. On a path without a realm in the
context, the handler logs at debug and records nothing, as the membership
handler does.

### Workflow steps

```
onWorkflowStep(event):
    skip unless resourceType is USERS
    skip if the step id is join-group, leave-group, grant-role,
        revoke-role, or delete-user
    skip if realm is null or the realm does not use "scim"
    submit to the realm's components: replaceIfChanged(user)
```

The event fires on the workflow runner's session, after the step's own
transaction committed. The plugin does not enlist in the runner's session;
it submits the send to the worker pool at once. The worker reads the user
in its own session. A user that no longer exists is skipped.

A custom step provider is handled like the built-in steps that fire no
event. The hash skip makes a step that changes nothing cost one apply and
no request.

### Admin paths

The listener sends a user synchronously in these branches. Each one gets a
`PendingChanges.userSent` call after its dispatch:

- admin `USER` `CREATE` and `UPDATE`,
- admin `REALM_ROLE_MAPPING` and `CLIENT_ROLE_MAPPING` for `users/...`,
- `VERIFY_EMAIL`, `UPDATE_EMAIL`, and `UPDATE_PROFILE`.

The `REGISTER` (broker) and group-membership branches already do this.

### Load and memory

- One recorded entry per user per transaction, as for memberships. A bulk
  user create in one transaction records one entry per new user, and the
  commit-time send reads one mapping row for each. With the mapping check
  first, an unmapped user costs one indexed read and no apply.
- A workflow runs steps on many users in one scheduled pass. Each step
  submits one task to the bounded worker queue. When the queue is full,
  the runner thread waits, the same back-pressure the other async sends
  have.

## Configuration and docs

- `docs/configuration.md`, scim event listener: a paragraph for role
  changes and workflow steps, with the version table above.
- The "no admin event" list: workflow steps are sent on 26.6+, direct role
  changes on 26.4+.

## Testing

### Unit

- The reflection lookup finds the events when the classes exist (tests run
  against the 26.0.8 SPI, so the lookup must also be testable with a fake
  event class).
- `roleChanged` records `IF_CHANGED`, a stronger mode wins, and a sent user
  is not recorded.
- The workflow handler skips non-user resources and the five step ids.
- Each admin branch marks the user as sent.
- `replaceIfChanged` does not apply the model when there is no mapping.

### Integration (WireMock)

- Keycloak 26.8.2 only (skipped on older versions, as the membership IT is):
  - A workflow `set-user-attribute` step on a mapped user sends one PUT
    with the new attribute.
  - A direct role grant through a path with no admin event sends one PUT.
    A workflow `grant-role` step is that path.
- All versions: an admin user create sends one POST and no PUT. Keycloak
  grants the default role when it creates a user, so on 26.4+ this test
  fails without decision 3.

## Decisions on review

The two open questions took the recommended answers:

1. **Workflow step filter.** Send after every user step except the five
   that fire their own events. This covers custom step providers, and the
   hash skip makes a step that changes nothing cost no request.
2. **No create from a role event.** A role grant never creates a user. The
   changed users sync creates an eligible user at its next run. A create
   here would need a send without the hash skip, so every default-role
   grant would cost a PUT.

## Alternatives considered

- **Compile against a newer Keycloak.** Direct class references would be
  simpler, but the plugin could then fail to load on 26.0.8. Reflection
  keeps one jar for all versions.
- **Rely on the changed users sync only.** It is simpler, but the delay is
  the sync period. These events send within seconds.
- **Send role events synchronously.** Internal role events fire inside
  other providers' work, often in bulk. A synchronous send would put SCIM
  latency inside those paths, as decision 1 of the membership work avoided.
