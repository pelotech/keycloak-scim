# Test the connection from the admin console

**Status:** approved design
**Date:** 2027-01-01
**Release:** 3.0
**Keycloak:** 26.5.7 to 26.8.x

## Problem

The admin API can test the connection of a SCIM component:
`POST /admin/realms/{realm}/scim/components/{componentId}/test-connection`.
The admin console has no control for it. An admin must get a token and
use `curl`. The roadmap asks for a "Test connection" button in the
console.

The plugin cannot change the console code. The console is a compiled
React bundle. The plugin has no JavaScript build, and the design must
not add one.

## What the console gives a provider

The console draws the form of a user storage provider from the
`ProviderConfigProperty` list of its factory
(`CustomProviderSettings.tsx`). The form has one action: Save. The
header menu has the sync and unlink actions of every synchronizable
provider. A provider cannot add an item to it.

## Options

### 1. The UI extension SPIs (`UiTabProvider`, `UiPageProvider`)

These SPIs are in `org.keycloak.services.ui.extend`. The console shows
a tab or a page, and draws its form from `ProviderConfigProperty`
metadata.

- The console shows them only with the feature `declarative-ui`. This
  feature is `EXPERIMENTAL` in 26.5, 26.6, 26.8 and on `main`. An
  experimental feature has no support, and most production servers do
  not turn it on.
- A tab shows only on pages that use `RoutableTabs`. The custom user
  storage page does not use it, so a tab cannot go on the SCIM form.
- The only action of the tab or page form is Save, which stores a
  component of the UI type. A test would run as a side effect of that
  save.

Rejected: it needs an experimental feature and gives no better control
than option 4.

### 2. A config property type that shows a button or a link

The console has no button type. The `Url` type (`UrlComponent.tsx`)
shows the form value as a link. A link opens a new tab with a `GET`.
The new tab has no admin token, because the console keeps the token in
JavaScript memory, not in a cookie. The test route needs a `POST` with
a bearer token.

Rejected: a link cannot call the route.

### 3. A page that the plugin serves, or a custom admin theme

- A page under `/realms/{realm}/...` cannot get a console token. The
  console client accepts only redirect URIs under
  `/admin/{realm}/console/`. The page could read the login cookie, but
  cookie auth on an admin action is open to cross-site requests. The
  admin API does not use cookie auth for this reason.
- A custom admin theme can add a script to `index.ftl`. The script must
  find the form in the page and get the token from the console. Both
  change between console versions. Each admin must also select the
  theme.

Rejected: not secure, or not stable from 26.5 to 26.8.

### 4. Test on save (chosen)

Add one check box to the SCIM form: "Connection: test on save". Keycloak
calls the factory's `validateConfiguration` on each create and update
of a component, before it stores it. When the box is on, the plugin
runs the connection test there, with the settings in the form. A
failed test stops the save. The console shows the test's message in
its error alert. A good test lets the save go on, and the console shows
its usual "saved" alert.

The plugin removes the key from the config in `validateConfiguration`,
so Keycloak never stores it. The box is a one-time action, not a
setting. A realm export never has it, and a realm import or an
infrastructure-as-code tool never runs the test.

Why this option:

- It uses only the Save button and a check box, which every supported
  console version has. No JavaScript, no theme, no experimental
  feature.
- It tests the settings in the form, also settings that are not saved
  yet. The REST route tests the saved settings, unless the caller sends
  a body.
- It reuses `ConnectionTest`, so the checks and the messages are the
  same as the REST route's.

## Design

- `ScimSettings.TEST_CONNECTION_ON_SAVE = "test-connection-on-save"`.
  A `BOOLEAN_TYPE` property, default `false`, as the last field of the
  form, next to the Save button.
- `validateConfiguration` reads the flag and removes the key first.
  It runs the test last, after all other checks pass, so a bad value
  fails fast and does not send a request.
- `ConnectionTest.runBeforeSave` runs the test on a copy of the model
  with the id `<id>~test`, as the REST test with a body does. The copy
  shares no cached `/ServiceProviderConfig` or OAuth token with the
  live component. The plugin drops the test's OAuth token after the
  test.
- A failed test throws `ComponentValidationException("{0}", message)`.
  Keycloak formats the message with `MessageFormat`. The server's
  answer in the message can have `{` or `'`, so the message goes in as
  a parameter, which `MessageFormat` does not parse.
- The message starts with "Connection test failed", then the problem
  value and the detail of the REST result.

## Limits

- **Not a real button.** The admin turns on the box and clicks Save.
  The console disables Save when the form has no change. The check box
  is a change, so Save is active.
- **A good test also saves.** To test without a save, use the REST
  route.
- **The box stays on in the form** after a save, because the console
  keeps the submitted values. The next save tests again. A reload shows
  the box off.
- **A new component**: the console leaves the page after a good save.
  A failed test keeps the form, and nothing is stored.
- **The save waits for the test.** The test uses the interactive
  timeouts of `ScimClient.forInteractive` (1 s to get a slot, 3 s
  connect, 10 s read, with the sync retries). A server that does not
  answer holds the admin request for this time.
- **The test sends the saved secrets to the URL in the form.** A new
  URL with a masked secret sends the saved secret to the new URL. The
  REST route refuses this and asks for the secret again. A save gives
  no new risk: the save needs `manage-realm`, and the next sync sends
  the same secret to the same URL.
- **The success result is not shown.** The console shows "saved", not
  the fields of the server's `/ServiceProviderConfig`. The REST route
  shows them.
- **Admin API callers** can send `test-connection-on-save: ["true"]` in
  a component create or update, with the same effect.
