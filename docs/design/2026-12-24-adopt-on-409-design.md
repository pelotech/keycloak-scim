# Adopt the existing server user on a create 409

**Status:** approved design
**Date:** 2026-12-24

## Problem

A user create can get HTTP `409`: the server already has the user. Today
both create paths count this as a failure and save no mapping.

- The single path (`ScimClient.handleCreateResponse`) throws on any
  non-2xx. Events, sync, and the `/Bulk` fall-back use it.
- The `/Bulk` create path counts a `409` operation as failed.

A `409` can come from the plugin itself. The plugin retries a whole
`/Bulk` request after a `5xx`, a `429` or a transport error. A server that
applied some creates before it failed answers `409` for them on the retry.
The user then has no mapping, and each later create gets `409` again. Only
a sync with an import mode such as `match-only` repairs it.

## Decision

### The setting

Add a list setting, `users-adopt-on-conflict`:

- `external-id` (default): adopt a server user whose `externalId` is the
  Keycloak user id.
- `external-id-or-username`: also adopt by `userName` when no server user
  has the `externalId`.
- `off`: a `409` is a failure, as before.

The default is on, because the change applies only where the result is a
failure today. The plugin sets `externalId` to the Keycloak user id
(`UserAdapter.toSCIM`). So a server user with that `externalId` was made
by this Keycloak user, through this plugin or a copy of its data. A match
by `userName` can link the wrong account on a server that other systems
also write to. So `userName` needs an opt-in.

### Lookup

On a `409` for a user, the plugin sends
`GET /Users?filter=externalId eq "<Keycloak id>"&count=2`. With
`external-id-or-username` and no result, it then sends
`GET /Users?filter=userName eq "<userName>"&count=2`. The `userName` is
the value the create sent, so `users-username-source` applies.

- The filter value is a JSON string (RFC 7644, section 3.4.2.2). Jackson
  writes it, so `"` and `\` are escaped. The filter is URL-encoded.
- `count=2` keeps the response small. Two results are enough to see that
  a match is not unique.
- The lookup uses the `create` retry, the auth headers, the timeouts and
  the bounded response read. It records the request timer with
  `operation=find`.
- At most two lookups for each `409`, each with the create retries. No loop.

### When the plugin adopts

The plugin adopts only when all these are true:

1. The lookup lists exactly one resource. Zero, or two or more: no adopt.
2. The listed resource has the value the plugin asked for. A server that
   ignores the filter can list a user that does not match. `userName`
   compares without case (RFC 7643 sets `caseExact` false for it);
   `externalId` compares with case.
3. The resource has an `id`.
4. Its `externalId` is empty or is this Keycloak user id. Another value
   means that the server user belongs to another Keycloak user.
5. No mapping row of this component points to that server id. Such a row
   belongs to another Keycloak user, or to a deactivated one.

Otherwise the create fails as before. A WARN names the reason. A failed
lookup (a non-2xx answer) also leaves the `409` failure, with a WARN. A
transport failure on the lookup throws a transient error, as for other
requests.

### After the adopt

The plugin saves the mapping with the server id. Then it sends a replace
(`PUT`, or `PATCH` with `users-update-method=patch`) so the server user
matches Keycloak. The body hash stays empty, as after a create, so the
next changed sync sends the user again.

If the replace fails, the error goes up and the caller counts a failure.
A sync page and the `/Bulk` lane keep their transaction, so the mapping
stays and the next update or changed sync sends the user. An admin change
keeps it too with `admin-on-failure=keep-change` (the default). With
`undo-change` or `undo-if-temporary`, the event's transaction rolls back,
and the mapping with it. The next create of that user gets `409` again and
adopts again. Adoption is safe to repeat.

In `external-id-or-username` mode, a server that rejects the `externalId`
lookup (for example `400 invalidFilter`) still gets the `userName` lookup.

An adopt counts as a create: in `BulkResult.created`, in the sync `added`
count, and as the return value of the create call. The caller asked for a
create, and the result is the same as a good create: the server has the
user and Keycloak has the mapping. The request timer still records each
request with its real status (`create` with `client_error`, then `find`,
then `replace`), so the `409` stays visible.

### Where

- The single create path: events, sync, `users-create-on-update`, and the
  `/Bulk` fall-back. They all go through `handleCreateResponse`.
- A `409` operation in a `/Bulk` create response.

Groups came later; see "Groups" below. The re-create in
the replace path (after a `404`) is out of scope too: it does not call
`handleCreateResponse`, so a `409` there fails as before.

## Tests

- Unit (`ScimClientAdoptTest`): adopt by `externalId`; adopt by
  `userName` only with `external-id-or-username`; `off`; zero matches;
  two matches; a match that another user maps to; a match with another
  `externalId`; a listed user that does not match the filter; filter
  escaping (`ScimWireTest`); a `409` operation in a `/Bulk` create.
- Integration (`ScimAdoptOnConflictIT`): WireMock answers `409` to
  `POST /Users` and lists one user for the filter. The plugin saves the
  mapping and sends `PUT` to that server id.

## Groups

A group create can get `409` for the same reasons. The first version of
this design left groups out, on the belief that the plugin sets no group
`externalId`. That was wrong: `GroupAdapter.toSCIM` sets `externalId` to
the Keycloak group id, and the PATCH sends it too.

### The setting

Add `groups-adopt-on-conflict`, with `external-id` (default),
`external-id-or-display-name` and `off`. It is a new setting, not a
second use of `users-adopt-on-conflict`, for two reasons. The second
lookup differs (`displayName`, not `userName`). And the risk differs: an
operator can trust `userName` on a server and still have groups with the
same name under different parents.

### Lookup and checks

The same code as for users (`ScimClient.findAdoptable`). The first lookup
is `GET /Groups?filter=externalId eq "<Keycloak group id>"&count=2`. With
`external-id-or-display-name`, when that lookup finds nothing or the
server rejects it, the second lookup is by `displayName`. `displayName`
compares without case (RFC 7643 sets `caseExact` false for it). The five
checks of "When the plugin adopts" apply unchanged. The same bounds
apply: at most two lookups, each with the create retries.

### After the adopt

The plugin saves the mapping. Then it sends a replace with the full
member list, the same body a sync sends: `PATCH` with a `replace` of
`members` (or a `remove` when the group has none), or a `PUT` with
`groups-update-method=put`. The adapter already holds the remote ids of
the members from `apply(GroupModel)`, so no new member code is needed.
The adopt counts as a create.

### Where

- The admin event create and the sync group stage. Both go through
  `handleCreateResponse`.
- The LDAP membership path (`provisionGroupForMembership`). It adopts,
  but only saves the mapping. Its adapter has no members on purpose:
  reading the members of a federated group imports them again. A `PUT`
  or a member `replace` from it would clear the server members. The
  member add that follows uses the saved mapping.
- Not covered: the group lane and the reconciler create no groups. The
  re-create after a `404` stays out of scope, as for users.

### Group tests

- Unit (`ScimClientAdoptTest`): adopt by `externalId` with `PATCH` and
  with `PUT`, both with the members; `displayName` only with the
  setting; `off`; two matches; another `externalId`; a listed group that
  does not match; a group that another mapping owns; a rejected
  `externalId` lookup that falls back to `displayName`; the LDAP path
  saves the mapping and sends no replace.
- Integration (`ScimGroupAdoptOnConflictIT`): `POST /Groups` gets `409`
  and the filter lists one group. The plugin sends the group to that id.
  A later membership change goes to the same id with no second `POST`.
