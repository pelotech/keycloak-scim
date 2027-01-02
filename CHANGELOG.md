# Changelog

## [3.0.0](https://github.com/pelotech/keycloak-scim/compare/v2.5.0...v3.0.0) (2027-01-02)


### ⚠ BREAKING CHANGES

* 3.0 does not read the setting keys from before 2.0. Start or save each component on 2.x before the upgrade. A save now rejects auth-method, users-update-method, and groups-update-method in another case, for example PATCH. The -D properties above have no effect: use the node options and users-bulk-batch-size. The reconcile dry run no longer returns usersToRemove and groupsToRemove: use the counts and the named items. See docs/upgrading-to-3.0.md.
* the status route no longer has node.pendingAsyncWork and node.pendingComponentWork. Use outbox.ready. See docs/upgrading-to-3.0.md.
* the node options dispatch-queue-capacity, dispatch-block-warn-seconds, bulk-drain-size, and shutdown-drain-seconds are removed, with the -D properties scim.dispatch.queueCapacity and scim.dispatch.blockWarnMs. A node that sets one logs a WARN. The metrics keycloak_scim_bulk_queue_size, keycloak_scim_backpressure_warnings_total, and the scim-dispatch executor meters are removed. See docs/upgrading-to-3.0.md.
* the admin-on-failure setting (and its old key rollback-strategy) is removed. A failed send now always keeps the Keycloak change, and the outbox retries it. Keycloak logs a warning at startup for a component that stores another value. See docs/upgrading-to-3.0.md.

### Features

* add the outbox table and its store ([#179](https://github.com/pelotech/keycloak-scim/issues/179)) ([a7d276f](https://github.com/pelotech/keycloak-scim/commit/a7d276fc7e842f63486983716779219ef5f4db60))
* pause the outbox of a component for a Retry-After ([#185](https://github.com/pelotech/keycloak-scim/issues/185)) ([77f20fb](https://github.com/pelotech/keycloak-scim/commit/77f20fb447729e4f081d7c7417c24003020e4b9a))
* remove the pre-2.0 setting keys, the old -D properties, and the dry run ID lists ([#186](https://github.com/pelotech/keycloak-scim/issues/186)) ([0b36424](https://github.com/pelotech/keycloak-scim/commit/0b36424adb57093b33bbd4006af03dd45b959ddf))
* send admin events through the outbox and remove admin-on-failure ([#181](https://github.com/pelotech/keycloak-scim/issues/181)) ([580306d](https://github.com/pelotech/keycloak-scim/commit/580306d7035846eedc7a3dea0ab07ec7c380caea))
* send internal changes through the outbox ([#180](https://github.com/pelotech/keycloak-scim/issues/180)) ([92e106f](https://github.com/pelotech/keycloak-scim/commit/92e106ff35b0a7c2cf7a62f53e41605ec73e1e84))
* send LDAP imports and bulk creates through the outbox ([#182](https://github.com/pelotech/keycloak-scim/issues/182)) ([62df76a](https://github.com/pelotech/keycloak-scim/commit/62df76aebee5ba54c8e06fc0ade98ef3edf3a51a))
* show the outbox in the status, list and retry failed rows ([#184](https://github.com/pelotech/keycloak-scim/issues/184)) ([01f9ac2](https://github.com/pelotech/keycloak-scim/commit/01f9ac2cbc0685c57099fe77b6a5cb1220a17f55))
* test the connection on save from the admin console ([#187](https://github.com/pelotech/keycloak-scim/issues/187)) ([5e2e384](https://github.com/pelotech/keycloak-scim/commit/5e2e384d878d061e951bb0ff506831ac750cd416))


### Documentation

* design the transactional outbox for 3.0 ([#177](https://github.com/pelotech/keycloak-scim/issues/177)) ([9ac2b07](https://github.com/pelotech/keycloak-scim/commit/9ac2b072d4ef8271357e27c0e2a7f3c48e601437))
* move the design docs to docs/design ([#178](https://github.com/pelotech/keycloak-scim/issues/178)) ([9f987d7](https://github.com/pelotech/keycloak-scim/commit/9f987d758fd6832e6b3a6cb8f8cec66d6b916608))
* plan 3.0 as the hardening and consolidation release ([#175](https://github.com/pelotech/keycloak-scim/issues/175)) ([9c41ed3](https://github.com/pelotech/keycloak-scim/commit/9c41ed365fb7720ab1ad57ce3924b578eeef8f3f))

## [2.5.0](https://github.com/pelotech/keycloak-scim/compare/v2.4.0...v2.5.0) (2026-12-31)


### Features

* apply schedule settings saved on another node within one minute ([#171](https://github.com/pelotech/keycloak-scim/issues/171)) ([988149c](https://github.com/pelotech/keycloak-scim/commit/988149c2905ff6a184698582c18ee258d15ef596))
* compare a sorted server with the mappings page by page in the drift check ([#172](https://github.com/pelotech/keycloak-scim/issues/172)) ([b217e37](https://github.com/pelotech/keycloak-scim/commit/b217e371499ff9752d0e8733b5a3f0f8d951bb2d))
* repair a server duplicate in the drift repair ([#173](https://github.com/pelotech/keycloak-scim/issues/173)) ([7aa768a](https://github.com/pelotech/keycloak-scim/commit/7aa768a9129f299b3dc038d9dcd7b4b1129acabb))
* send all user attributes again in a full sync ([#166](https://github.com/pelotech/keycloak-scim/issues/166)) ([79a448e](https://github.com/pelotech/keycloak-scim/commit/79a448e54bd4bb0a922ae1c8645a7b55497538ae))
* send If-Match on PATCH and in /Bulk replaces ([#174](https://github.com/pelotech/keycloak-scim/issues/174)) ([b5f7dad](https://github.com/pelotech/keycloak-scim/commit/b5f7dad9e15e33aad209516b2e728eb1154b2bf7))
* show the last role refresh and the pending work of each component in the status ([#170](https://github.com/pelotech/keycloak-scim/issues/170)) ([09eecca](https://github.com/pelotech/keycloak-scim/commit/09eecca0ff6c4d755fb51d1d75917456bc14b6ff))


### Tests

* check a Keycloak restart and concurrent admin changes ([#169](https://github.com/pelotech/keycloak-scim/issues/169)) ([784e3c3](https://github.com/pelotech/keycloak-scim/commit/784e3c3a8792dc2876f9297218abb9968297ae0f))
* check TLS, LDAP auth failures and special-character names ([#168](https://github.com/pelotech/keycloak-scim/issues/168)) ([1faedef](https://github.com/pelotech/keycloak-scim/commit/1faedefc427d636db340f303cf9b4c57ee8b580e))

## [2.4.0](https://github.com/pelotech/keycloak-scim/compare/v2.3.0...v2.4.0) (2026-12-30)


### Features

* name the users and groups in the reconcile dry run, and count them ([#163](https://github.com/pelotech/keycloak-scim/issues/163)) ([f33aa96](https://github.com/pelotech/keycloak-scim/commit/f33aa96361ac3f0026dadcabbfa599be562f3e7b))
* PATCH only the user attributes that changed ([#161](https://github.com/pelotech/keycloak-scim/issues/161)) ([4f43f2c](https://github.com/pelotech/keycloak-scim/commit/4f43f2ca66945248ef943134c709e66f805afc0e))
* remove stale groups in bulk, and deactivate in bulk with put ([#164](https://github.com/pelotech/keycloak-scim/issues/164)) ([9f5e1a9](https://github.com/pelotech/keycloak-scim/commit/9f5e1a973a7167d550c090ee18791f78535f65f7))
* send If-Match on replaces, and count changes made on the server ([#159](https://github.com/pelotech/keycloak-scim/issues/159)) ([017a304](https://github.com/pelotech/keycloak-scim/commit/017a304754562bd88cd00ab7b3eaec7daeee232b))
* send the members of a large group create in batches ([#162](https://github.com/pelotech/keycloak-scim/issues/162)) ([9744051](https://github.com/pelotech/keycloak-scim/commit/97440510cb70a4fc90d41c823a129013fe0942a6))


### Tests

* check bulk replaces, bulk deletes and an empty member list against a real server ([#165](https://github.com/pelotech/keycloak-scim/issues/165)) ([5426e0c](https://github.com/pelotech/keycloak-scim/commit/5426e0cbe4ce0c0e16687b4d78d1e7db8821bf12))

## [2.3.0](https://github.com/pelotech/keycloak-scim/compare/v2.2.0...v2.3.0) (2026-12-30)


### Features

* read each mapped group when the server's list has no members ([#154](https://github.com/pelotech/keycloak-scim/issues/154)) ([a1022e3](https://github.com/pelotech/keycloak-scim/commit/a1022e3d118591fd8b5e7c5d0a52d7e2bda3b6a3))
* repair drift with repair=true on the drift route ([#155](https://github.com/pelotech/keycloak-scim/issues/155)) ([d05f067](https://github.com/pelotech/keycloak-scim/commit/d05f067515fc979ec299865eb55571e1b9a3925b))
* run the drift check in the background at an interval ([#156](https://github.com/pelotech/keycloak-scim/issues/156)) ([79ff384](https://github.com/pelotech/keycloak-scim/commit/79ff384bba95761096faea7c2c290b8311ad7d53))
* send one user or group to every SCIM component of the realm ([#153](https://github.com/pelotech/keycloak-scim/issues/153)) ([265edb3](https://github.com/pelotech/keycloak-scim/commit/265edb38a85024562b2a852c8781884136e55a8d))
* test unsaved settings and the user read in test-connection ([#152](https://github.com/pelotech/keycloak-scim/issues/152)) ([0913e3e](https://github.com/pelotech/keycloak-scim/commit/0913e3e735d6bf4aa9f4878d705e9a5a21ac4a7d))


### Bug fixes

* read the id of a /Bulk create from its location ([#158](https://github.com/pelotech/keycloak-scim/issues/158)) ([d74caa8](https://github.com/pelotech/keycloak-scim/commit/d74caa851355e9236f63722b9aa565438f94c687))

## [2.2.0](https://github.com/pelotech/keycloak-scim/compare/v2.1.0...v2.2.0) (2026-12-29)


### Features

* add a read-only drift check for each SCIM component ([#149](https://github.com/pelotech/keycloak-scim/issues/149)) ([eba4d23](https://github.com/pelotech/keycloak-scim/commit/eba4d2336ae7f54419d8ad8a1fdf5f351657ebc1))
* add a test-connection route for each SCIM component ([#145](https://github.com/pelotech/keycloak-scim/issues/145)) ([91762e8](https://github.com/pelotech/keycloak-scim/commit/91762e8922e2deeaddcf2ba0340bb13ea25719a2))
* add routes that send one user or group now ([#146](https://github.com/pelotech/keycloak-scim/issues/146)) ([1c026c2](https://github.com/pelotech/keycloak-scim/commit/1c026c282382685147764517cb4e62ba521a6eef))


### Refactors

* split ScimClient into smaller classes ([#147](https://github.com/pelotech/keycloak-scim/issues/147)) ([45abc03](https://github.com/pelotech/keycloak-scim/commit/45abc03a3df31b4e30bf7d2dcf222bfb5f205bde))

## [2.1.0](https://github.com/pelotech/keycloak-scim/compare/v2.0.0...v2.1.0) (2026-12-29)


### Features

* add a status route for each SCIM component ([#144](https://github.com/pelotech/keycloak-scim/issues/144)) ([bc35e48](https://github.com/pelotech/keycloak-scim/commit/bc35e48a55596286803665828f9a44dac8ef90ba))
* follow the server's /ServiceProviderConfig over the component settings ([#141](https://github.com/pelotech/keycloak-scim/issues/141)) ([7f3d76e](https://github.com/pelotech/keycloak-scim/commit/7f3d76efc084e99675abf582b6504e305f659e46))
* guard the reconciler against mass removal, and add a dry run ([#142](https://github.com/pelotech/keycloak-scim/issues/142)) ([a21be6c](https://github.com/pelotech/keycloak-scim/commit/a21be6c8f6d4772c8a350c4ea68f8cde030283b0))
* send the reconciler's user removals in /Bulk requests ([#139](https://github.com/pelotech/keycloak-scim/issues/139)) ([b4fc94e](https://github.com/pelotech/keycloak-scim/commit/b4fc94e36aa8712fab1d826b0747452db5fcf39c))
* split the sync PATCH of a large group by groups-patch-batch-size ([#137](https://github.com/pelotech/keycloak-scim/issues/137)) ([9729b8b](https://github.com/pelotech/keycloak-scim/commit/9729b8b28d371f4a177e09859c69f67d4a535229))
* wait for the server's Retry-After before a retry ([#143](https://github.com/pelotech/keycloak-scim/issues/143)) ([cce81f7](https://github.com/pelotech/keycloak-scim/commit/cce81f7efa4b936da4a7844150fe65e92fa5f92a))


### Bug fixes

* count a running role refresh in keycloak_scim_async_pending ([#138](https://github.com/pelotech/keycloak-scim/issues/138)) ([781979f](https://github.com/pelotech/keycloak-scim/commit/781979f7e8e23599fcd92dbe28a68b9d111e0208))


### Documentation

* add the 2.1 items from the 2.0 rehearsal to the roadmap ([#135](https://github.com/pelotech/keycloak-scim/issues/135)) ([6cf9677](https://github.com/pelotech/keycloak-scim/commit/6cf9677aa9565e632b1ae941c5452c6f522459ff))
* add the 2.1, 2.2 and 3.0 ideas to the roadmap ([#140](https://github.com/pelotech/keycloak-scim/issues/140)) ([63b14d9](https://github.com/pelotech/keycloak-scim/commit/63b14d9bcb5ffe3be244fb7b00933d929f01d079))

## [2.0.0](https://github.com/pelotech/keycloak-scim/compare/v1.11.0...v2.0.0) (2026-12-25)


### ⚠ BREAKING CHANGES

* require Keycloak 26.5 or later ([#122](https://github.com/pelotech/keycloak-scim/issues/122))
* the changed users sync now sends groups, and the first changed sync after the upgrade sends every group once.
* the reconcile route, its query parameter, and its response body changed. The /scim-reconcile metrics routes are gone.
* rename and explain the SCIM component settings ([#105](https://github.com/pelotech/keycloak-scim/issues/105))

### Features

* accept vault references in the SCIM secret settings ([#107](https://github.com/pelotech/keycloak-scim/issues/107)) ([6de2af9](https://github.com/pelotech/keycloak-scim/commit/6de2af9902eb496ea7b1fda6a6d9f839079a6f38))
* adopt the existing server group when a create gets 409 ([#132](https://github.com/pelotech/keycloak-scim/issues/132)) ([3f48fce](https://github.com/pelotech/keycloak-scim/commit/3f48fce5347ea68e0ced77395db0331860c190f7))
* adopt the existing server user when a create gets 409 ([#127](https://github.com/pelotech/keycloak-scim/issues/127)) ([f26dba9](https://github.com/pelotech/keycloak-scim/commit/f26dba9375fa51c647d7fcded64e75cb872aa7c4))
* coalesce group membership changes ([#116](https://github.com/pelotech/keycloak-scim/issues/116)) ([a7b31d7](https://github.com/pelotech/keycloak-scim/commit/a7b31d786224071b309641ee091b8eb916adbe63))
* drain the SCIM queues on shutdown ([#115](https://github.com/pelotech/keycloak-scim/issues/115)) ([91713c7](https://github.com/pelotech/keycloak-scim/commit/91713c7c45f84ea8e594a4d4bdaad7c004d99a56))
* drain the SCIM queues on shutdown by default ([#121](https://github.com/pelotech/keycloak-scim/issues/121)) ([9c3006a](https://github.com/pelotech/keycloak-scim/commit/9c3006a6d1cd7e0028b19cda16e895b90141929a))
* find the OAuth token endpoint by discovery and support client_secret_post ([#111](https://github.com/pelotech/keycloak-scim/issues/111)) ([d5ebde6](https://github.com/pelotech/keycloak-scim/commit/d5ebde6955783a9e74b919d88b42c5bf3be65666))
* move reconcile to the admin API and export metrics to /metrics ([#114](https://github.com/pelotech/keycloak-scim/issues/114)) ([548c9ef](https://github.com/pelotech/keycloak-scim/commit/548c9efad4db55a66a8dc26f0599efa1e8721fc7))
* read the SCIM node settings as SPI options ([#108](https://github.com/pelotech/keycloak-scim/issues/108)) ([f2ba625](https://github.com/pelotech/keycloak-scim/commit/f2ba625aa115ead8ece065601fc4d2d495716869))
* rename and explain the SCIM component settings ([#105](https://github.com/pelotech/keycloak-scim/issues/105)) ([d41065a](https://github.com/pelotech/keycloak-scim/commit/d41065a0657b9402a1d47266e5cc88a147ab8e23))
* require Keycloak 26.5 or later ([#122](https://github.com/pelotech/keycloak-scim/issues/122)) ([2c602ae](https://github.com/pelotech/keycloak-scim/commit/2c602aef408a6f7a4d50b577554e992261410e2c))
* send full-sync user replaces through SCIM /Bulk ([#123](https://github.com/pelotech/keycloak-scim/issues/123)) ([f8f87ea](https://github.com/pelotech/keycloak-scim/commit/f8f87ea6f4e75597814802febc8bd2a3a69310c2))
* send group members in the changed and full syncs ([#113](https://github.com/pelotech/keycloak-scim/issues/113)) ([8bb6b09](https://github.com/pelotech/keycloak-scim/commit/8bb6b093e5a2dcddbe6799b5e4909eea3dbbb51b))


### Bug fixes

* clear the group hash after the membership change commits ([#130](https://github.com/pelotech/keycloak-scim/issues/130)) ([3ad94b4](https://github.com/pelotech/keycloak-scim/commit/3ad94b4e48690e7220814483a98747aa234ec23d))
* do not retry a request that gets HTTP 501 ([#126](https://github.com/pelotech/keycloak-scim/issues/126)) ([998243a](https://github.com/pelotech/keycloak-scim/commit/998243a30e0e205e2c09347bc37fbcfba1a0bfc7))
* end the coalesce wait when the group lane queue is full ([#134](https://github.com/pelotech/keycloak-scim/issues/134)) ([7736755](https://github.com/pelotech/keycloak-scim/commit/773675580728f2c062d060008471075d3c716397))
* keep LDAP open while the shutdown drain runs ([#128](https://github.com/pelotech/keycloak-scim/issues/128)) ([1d3c710](https://github.com/pelotech/keycloak-scim/commit/1d3c710b720ff23feba02853468adf1746a1ceb2))
* limit the size of the OAuth token response ([#120](https://github.com/pelotech/keycloak-scim/issues/120)) ([b7796eb](https://github.com/pelotech/keycloak-scim/commit/b7796eb07055a5a529291c5d312acb542db20610))
* resend a group after membership changes that cancel out ([#124](https://github.com/pelotech/keycloak-scim/issues/124)) ([dc9da28](https://github.com/pelotech/keycloak-scim/commit/dc9da285069ac76cce50c2e59f55164a18164ec3))
* send user creates one at a time when the server refuses /Bulk ([#125](https://github.com/pelotech/keycloak-scim/issues/125)) ([543b4cc](https://github.com/pelotech/keycloak-scim/commit/543b4cc16bb8c08a8df81ee7f1852f88b1bf1de1))
* try the userName lookup when the server rejects the externalId filter ([#131](https://github.com/pelotech/keycloak-scim/issues/131)) ([835a687](https://github.com/pelotech/keycloak-scim/commit/835a687ea3142c72e0ee4d0de717874c3832de4c))


### Tests

* fix two integration tests and refresh the shard weights ([#118](https://github.com/pelotech/keycloak-scim/issues/118)) ([dd574ea](https://github.com/pelotech/keycloak-scim/commit/dd574ea93cf8eea68b299cd1a3358c344ff0eab0))
* rehearse a large group migration ([#133](https://github.com/pelotech/keycloak-scim/issues/133)) ([cf112c8](https://github.com/pelotech/keycloak-scim/commit/cf112c84f1d21193ca5e2f753dad4064b1c4727c))
* start Keycloak faster in the integration tests ([#117](https://github.com/pelotech/keycloak-scim/issues/117)) ([b3bf754](https://github.com/pelotech/keycloak-scim/commit/b3bf75417c1a3f040ad87031bca11c79003982db))


### Documentation

* add an upgrade guide for 2.0 ([#129](https://github.com/pelotech/keycloak-scim/issues/129)) ([47ce2cf](https://github.com/pelotech/keycloak-scim/commit/47ce2cf858e1c82a5ac64e0faa5780416af30627))
* list the 2.0 save checks for coalescing and OAuth discovery ([#119](https://github.com/pelotech/keycloak-scim/issues/119)) ([77ac872](https://github.com/pelotech/keycloak-scim/commit/77ac872bf2ef2d3b9c66822ec60bbb51ac4273a4))
* show a vault reference example in the secret help texts ([#109](https://github.com/pelotech/keycloak-scim/issues/109)) ([075c7ae](https://github.com/pelotech/keycloak-scim/commit/075c7ae80ff40391fc9c6a563601eb735422477d))

## [1.11.0](https://github.com/pelotech/keycloak-scim/compare/v1.10.0...v1.11.0) (2026-12-22)


### Features

* page the sync import and send bulk creates on Keycloak's HTTP client ([#102](https://github.com/pelotech/keycloak-scim/issues/102)) ([3a30a77](https://github.com/pelotech/keycloak-scim/commit/3a30a779ba6aa5634af5d9e106d4f51d9043d9e9))
* send OAuth token requests with Keycloak's HTTP client ([#100](https://github.com/pelotech/keycloak-scim/issues/100)) ([14b4911](https://github.com/pelotech/keycloak-scim/commit/14b49115f528698df8c98ee6767425af1f45c927))


### Refactors

* add a sans-I/O SCIM wire layer and a Keycloak HTTP transport ([#99](https://github.com/pelotech/keycloak-scim/issues/99)) ([54587cd](https://github.com/pelotech/keycloak-scim/commit/54587cdaf14d00aebdd3b2fbc3cb9336e496d5b2))
* remove the SCIM SDK client ([#103](https://github.com/pelotech/keycloak-scim/issues/103)) ([202a6a2](https://github.com/pelotech/keycloak-scim/commit/202a6a234d7dc5803d1ed729956a60d02d4576c2))
* send single-resource SCIM requests on Keycloak's HTTP client ([#101](https://github.com/pelotech/keycloak-scim/issues/101)) ([d7aabc1](https://github.com/pelotech/keycloak-scim/commit/d7aabc18d215a1f684672e1bdcc146efee11cd64))


### Tests

* cover workflow steps without events, org member removal, and IdP role grants ([#96](https://github.com/pelotech/keycloak-scim/issues/96)) ([b124e4e](https://github.com/pelotech/keycloak-scim/commit/b124e4e237027accaee34643d0548bc5f73f4927))

## [1.10.0](https://github.com/pelotech/keycloak-scim/compare/v1.9.0...v1.10.0) (2026-12-19)


### Features

* add group-filter and group-subgroup-of settings to limit group propagation ([#84](https://github.com/pelotech/keycloak-scim/issues/84)) ([7348705](https://github.com/pelotech/keycloak-scim/commit/7348705212a1b288fd9d8d5cf7d5a4902c025b39))
* add optional user-provision-on-update setting ([#75](https://github.com/pelotech/keycloak-scim/issues/75)) ([626d7cb](https://github.com/pelotech/keycloak-scim/commit/626d7cbdf659cf6030035543f066635bcc752fba))
* changed-users sync sends only users whose SCIM body changed ([#91](https://github.com/pelotech/keycloak-scim/issues/91)) ([d06aef0](https://github.com/pelotech/keycloak-scim/commit/d06aef01801aeb1de539997b49bb0c6220e1d62b))
* push users created by an identity provider's first login ([#85](https://github.com/pelotech/keycloak-scim/issues/85)) ([11e004b](https://github.com/pelotech/keycloak-scim/commit/11e004b065c67494d820bcea6be3637bc056a9ba))
* send a user changed by an identity provider at login ([#89](https://github.com/pelotech/keycloak-scim/issues/89)) ([a0b0672](https://github.com/pelotech/keycloak-scim/commit/a0b06727d9fb3484084705129ad62a011f38f713))
* send group memberships that change inside Keycloak ([#88](https://github.com/pelotech/keycloak-scim/issues/88)) ([12e871d](https://github.com/pelotech/keycloak-scim/commit/12e871db791db02a254e1aa066ac25b82a3c82a7))
* send user deletes from every Keycloak path ([#90](https://github.com/pelotech/keycloak-scim/issues/90)) ([c7b19fd](https://github.com/pelotech/keycloak-scim/commit/c7b19fda927f44b8a4ef70c2e6cf69097bde7fd6))
* send users changed by role grants and workflow steps ([#92](https://github.com/pelotech/keycloak-scim/issues/92)) ([793c54a](https://github.com/pelotech/keycloak-scim/commit/793c54aa37190b5cb6235f616ec6741648510f59))


### Bug fixes

* bound how long an admin waits on a failing SCIM server ([#73](https://github.com/pelotech/keycloak-scim/issues/73)) ([96d3cae](https://github.com/pelotech/keycloak-scim/commit/96d3caec1313edd5914dc06145f576137522ba0b))
* LDAP sync no longer pushes a stale cached user state to SCIM ([#95](https://github.com/pelotech/keycloak-scim/issues/95)) ([0bfb79e](https://github.com/pelotech/keycloak-scim/commit/0bfb79eb902bd4116cca1652ee5ce1ca72cdfeb6))
* send a new user's group memberships when group-patchOp is on ([#86](https://github.com/pelotech/keycloak-scim/issues/86)) ([1b259ab](https://github.com/pelotech/keycloak-scim/commit/1b259ab2d06e7ec70935b592a3d9b47b90920e45))


### Tests

* backdate the simulated crash so the stale-lease test runs in 18 s ([#80](https://github.com/pelotech/keycloak-scim/issues/80)) ([6b4509e](https://github.com/pelotech/keycloak-scim/commit/6b4509e8de6a30ec0502ccbf3919833704fcaa79))
* cover the brokered login that a required action delays ([#94](https://github.com/pelotech/keycloak-scim/issues/94)) ([c0ce5ec](https://github.com/pelotech/keycloak-scim/commit/c0ce5ecac3c1ee244a8bec9f9c2b5cbe2c9ac2bd))
* keep one Keycloak per test fork across integration classes ([#82](https://github.com/pelotech/keycloak-scim/issues/82)) ([8ceb1ef](https://github.com/pelotech/keycloak-scim/commit/8ceb1ef906719d58e2f826c5de2bafac8ff0b1b9))
* run integration classes in parallel and skip retry backoff in unit tests ([#78](https://github.com/pelotech/keycloak-scim/issues/78)) ([e9d88d7](https://github.com/pelotech/keycloak-scim/commit/e9d88d7ad673e077aeadd599bc382c1b7fddd000))
* wait for idle SCIM work instead of fixed settle sleeps ([#81](https://github.com/pelotech/keycloak-scim/issues/81)) ([10f842f](https://github.com/pelotech/keycloak-scim/commit/10f842f2a3534c465be5bc3529002b579b26f46e))


### Documentation

* add a contributing guide that explains signed commits ([#83](https://github.com/pelotech/keycloak-scim/issues/83)) ([84df791](https://github.com/pelotech/keycloak-scim/commit/84df79191cbd57d1b07907b3f0fd8e5be07af4cc))
* upgrade notes for 1.10 and a current roadmap ([#93](https://github.com/pelotech/keycloak-scim/issues/93)) ([095a574](https://github.com/pelotech/keycloak-scim/commit/095a5746ee74428208afc690ff6fe881459d560f))

## [1.9.0](https://github.com/pelotech/keycloak-scim/compare/v1.8.0...v1.9.0) (2026-11-11)


### Features

* default delete-mode to deactivate ([cff9593](https://github.com/pelotech/keycloak-scim/commit/cff95939c782b099a339fee66c9b39ccb0ecf92b))
* default group-patchOp to true ([cff9593](https://github.com/pelotech/keycloak-scim/commit/cff95939c782b099a339fee66c9b39ccb0ecf92b))
* send effective SCIM roles from composites and parent groups ([2174e83](https://github.com/pelotech/keycloak-scim/commit/2174e83889f6e17ce4c4a1542b84e1bc2fa64865))
* send role-structure changes through a delayed role refresh ([2174e83](https://github.com/pelotech/keycloak-scim/commit/2174e83889f6e17ce4c4a1542b84e1bc2fa64865))


### Bug fixes

* re-create a resource only after a 404, and keep its new remote id ([cff9593](https://github.com/pelotech/keycloak-scim/commit/cff95939c782b099a339fee66c9b39ccb0ecf92b))
* reject an unknown delete-mode value ([cff9593](https://github.com/pelotech/keycloak-scim/commit/cff95939c782b099a339fee66c9b39ccb0ecf92b))
* reuse SCIM connections when the server compresses responses ([#71](https://github.com/pelotech/keycloak-scim/issues/71)) ([b0ec210](https://github.com/pelotech/keycloak-scim/commit/b0ec2107291a859662fdd76b68dbaad9adefe05d))
* send single-valued extension values as scalars ([cff9593](https://github.com/pelotech/keycloak-scim/commit/cff95939c782b099a339fee66c9b39ccb0ecf92b))
* send the same attributes in a user PATCH as in a PUT, and send active as a boolean ([cff9593](https://github.com/pelotech/keycloak-scim/commit/cff95939c782b099a339fee66c9b39ccb0ecf92b))
* stop skipping the user named admin in sync-refresh ([cff9593](https://github.com/pelotech/keycloak-scim/commit/cff95939c782b099a339fee66c9b39ccb0ecf92b))


### Build

* drop Keycloak 25 support ([#68](https://github.com/pelotech/keycloak-scim/issues/68)) ([8ade8f6](https://github.com/pelotech/keycloak-scim/commit/8ade8f636b567fc80bbd902fc28a9dc8a68f1fd7))


### Documentation

* add upgrade notes for changes after 1.8.0 ([2174e83](https://github.com/pelotech/keycloak-scim/commit/2174e83889f6e17ce4c4a1542b84e1bc2fa64865))

## [1.8.0](https://github.com/pelotech/keycloak-scim/compare/v1.7.0...v1.8.0) (2026-09-28)


### Features

* one sync per component at a time ([#65](https://github.com/pelotech/keycloak-scim/issues/65)) ([e034530](https://github.com/pelotech/keycloak-scim/commit/e034530834062e3c7642c7ab5bb5f05e64d99d6e))

## [1.7.0](https://github.com/pelotech/keycloak-scim/compare/v1.6.1...v1.7.0) (2026-09-25)


### Features

* commit sync-refresh one page of users at a time ([#62](https://github.com/pelotech/keycloak-scim/issues/62)) ([5719346](https://github.com/pelotech/keycloak-scim/commit/5719346d72912bcb4de161ccfd10fa3e2001638a))
* paging core for sync-refresh, not yet wired in ([#61](https://github.com/pelotech/keycloak-scim/issues/61)) ([2e12f63](https://github.com/pelotech/keycloak-scim/commit/2e12f63408348ef4aea09e1ac0874cdfdaafec6b))


### Bug fixes

* a 429 no longer stops a sync, and skipped users are no longer counted as updated ([#60](https://github.com/pelotech/keycloak-scim/issues/60)) ([d5c82cc](https://github.com/pelotech/keycloak-scim/commit/d5c82cc040480b2ebcab61875a7c2712a7655f8c))


### Tests

* start only the containers a test class uses, and fix a readiness race ([#59](https://github.com/pelotech/keycloak-scim/issues/59)) ([056243f](https://github.com/pelotech/keycloak-scim/commit/056243fdada8fb7a06be14b69e26987491534f70))


### Documentation

* design record for the paged sync-refresh ([#58](https://github.com/pelotech/keycloak-scim/issues/58)) ([dc5e687](https://github.com/pelotech/keycloak-scim/commit/dc5e6877bd58c26ae7311e818cdcdfcf6383e815))
* streamline the documentation copy and fix stale claims ([#57](https://github.com/pelotech/keycloak-scim/issues/57)) ([3b1a170](https://github.com/pelotech/keycloak-scim/commit/3b1a170cb41bce4cc01dd068a11d00db8593965f))

## [1.6.1](https://github.com/pelotech/keycloak-scim/compare/v1.6.0...v1.6.1) (2026-09-02)


### Bug fixes

* require an admin token on the scim-reconcile endpoints ([#55](https://github.com/pelotech/keycloak-scim/issues/55)) ([23d737b](https://github.com/pelotech/keycloak-scim/commit/23d737ba1b2f72123f1a65746d68ac26b16095a2))


### Documentation

* design notes for SCIM failure handling ([#52](https://github.com/pelotech/keycloak-scim/issues/52)) ([f78e631](https://github.com/pelotech/keycloak-scim/commit/f78e631e1c6f0ff77b4e89b9db41b356752fdbbd))

## [1.6.0](https://github.com/pelotech/keycloak-scim/compare/v1.5.1...v1.6.0) (2026-08-29)


### Features

* optionally deactivate users on deprovision instead of deleting ([#50](https://github.com/pelotech/keycloak-scim/issues/50)) ([ef1685f](https://github.com/pelotech/keycloak-scim/commit/ef1685f5bdda7e3d4b2a3899a6a6a1781ced094e))

## [1.5.1](https://github.com/pelotech/keycloak-scim/compare/v1.5.0...v1.5.1) (2026-08-11)


### Bug fixes

* read component config without mutating it (ConcurrentModificationException) ([#49](https://github.com/pelotech/keycloak-scim/issues/49)) ([8c86edc](https://github.com/pelotech/keycloak-scim/commit/8c86edc223ddb9c3ffc1877e4afa1b2c7280fbe2))
* stop bundling BouncyCastle in the shaded provider JAR ([#48](https://github.com/pelotech/keycloak-scim/issues/48)) ([f0b5015](https://github.com/pelotech/keycloak-scim/commit/f0b501571eaf3212c0204711b997e3cb2534fc7d))


### Performance

* skip the redundant per-membership user replace for groups with no SCIM role ([#46](https://github.com/pelotech/keycloak-scim/issues/46)) ([8b6a8b1](https://github.com/pelotech/keycloak-scim/commit/8b6a8b102bb555b43bbbb9167cd4bdea318e38fa))

## [1.5.0](https://github.com/pelotech/keycloak-scim/compare/v1.4.1...v1.5.0) (2026-07-01)


### Features

* gate user SCIM propagation by an optional propagation-role ([#45](https://github.com/pelotech/keycloak-scim/issues/45)) ([3765433](https://github.com/pelotech/keycloak-scim/commit/37654336ebf9dacf9938caaad8a8742113466403))
* per-context SCIM failure handling (typed errors, optional rollback, batch skip/stop) ([#44](https://github.com/pelotech/keycloak-scim/issues/44)) ([e230947](https://github.com/pelotech/keycloak-scim/commit/e230947e45cd3fef55cbde607a68d01058818e0a))


### Documentation

* fix ImageVolume recipe — image-volume subPath is directory-only ([#41](https://github.com/pelotech/keycloak-scim/issues/41)) ([795740d](https://github.com/pelotech/keycloak-scim/commit/795740d5a32f1a47730f353150993dedbdfc9e35))

## [1.4.1](https://github.com/pelotech/keycloak-scim/compare/v1.4.0...v1.4.1) (2026-06-14)


### Bug fixes

* **reconcile:** defer boot-scan to PostMigrationEvent to avoid JPA 'emf is null' race ([#39](https://github.com/pelotech/keycloak-scim/issues/39)) ([55a4dfc](https://github.com/pelotech/keycloak-scim/commit/55a4dfc68d71e82fc199d96ed9dcbb78b671211a))

## [1.4.0](https://github.com/pelotech/keycloak-scim/compare/v1.3.0...v1.4.0) (2026-06-13)


### Features

* push SCIM extension attributes (Enterprise + custom schemas) ([#37](https://github.com/pelotech/keycloak-scim/issues/37)) ([018d2ba](https://github.com/pelotech/keycloak-scim/commit/018d2ba2bfc8449dc82f3078b2504119b30fb7e8))

## [1.3.0](https://github.com/pelotech/keycloak-scim/compare/v1.2.0...v1.3.0) (2026-06-12)


### Features

* **dispatch:** bounded-queue back-pressure + opt-in SCIM /Bulk user-create batching ([#35](https://github.com/pelotech/keycloak-scim/issues/35)) ([0ceb618](https://github.com/pelotech/keycloak-scim/commit/0ceb618f7e93f357a7d0cf4aa059d39d03dc174b))

## [1.2.0](https://github.com/pelotech/keycloak-scim/compare/v1.1.0...v1.2.0) (2026-06-12)


### Features

* **group:** propagate LDAP-federated users' group memberships to SCIM ([#31](https://github.com/pelotech/keycloak-scim/issues/31)) ([6da5e49](https://github.com/pelotech/keycloak-scim/commit/6da5e494f26d7916ac3e99a5439402b9eb7268e4))
* **group:** send delta PATCH for single membership changes ([#29](https://github.com/pelotech/keycloak-scim/issues/29)) ([1c977f4](https://github.com/pelotech/keycloak-scim/commit/1c977f4ab20632aa5cd468b1e0348edb9fbf3c33))
* **reconcile:** delete orphaned federated-group SCIM resources via member-presence ([#32](https://github.com/pelotech/keycloak-scim/issues/32)) ([0a6b2a8](https://github.com/pelotech/keycloak-scim/commit/0a6b2a8c5d5aa13b60fc839409599b703536db00))


### Bug fixes

* **ldap:** eliminate federated re-import loop via member-less group provisioning ([#33](https://github.com/pelotech/keycloak-scim/issues/33)) ([bfb91b9](https://github.com/pelotech/keycloak-scim/commit/bfb91b985319d2e59d6a36f2dcda281871fd1cb5))

## [1.1.0](https://github.com/pelotech/keycloak-scim/compare/v1.0.2...v1.1.0) (2026-06-08)


### Features

* retry transient SCIM and token-endpoint failures ([#26](https://github.com/pelotech/keycloak-scim/issues/26)) ([cb8ca31](https://github.com/pelotech/keycloak-scim/commit/cb8ca31b732461e4c40df85ee6f78924a82a82e3))
* **tracing:** add OTel span instrumentation for SCIM operations ([#28](https://github.com/pelotech/keycloak-scim/issues/28)) ([aeebe37](https://github.com/pelotech/keycloak-scim/commit/aeebe37afd42ff841e7807e9a5fecffddd33e74d))

## [1.0.2](https://github.com/pelotech/keycloak-scim/compare/v1.0.1...v1.0.2) (2026-06-07)


### Bug fixes

* skip mapping persistence when SCIM create is rejected ([#22](https://github.com/pelotech/keycloak-scim/issues/22)) ([6c9383e](https://github.com/pelotech/keycloak-scim/commit/6c9383e727691ee989933c0ad4d8c0018b262e1c))


### Refactors

* **core:** extract ScimAuthHeaders from ScimClient ([#25](https://github.com/pelotech/keycloak-scim/issues/25)) ([62e64ed](https://github.com/pelotech/keycloak-scim/commit/62e64ed60e0b4a48a3901ba30faeae4f7e02d850))


### Documentation

* **spec:** multi-extension deploy & docs restructure design ([#24](https://github.com/pelotech/keycloak-scim/issues/24)) ([0cf63fc](https://github.com/pelotech/keycloak-scim/commit/0cf63fc705fa58232c7b449ad43be1a92633d369))

## [1.0.1](https://github.com/pelotech/keycloak-scim/compare/v1.0.0...v1.0.1) (2026-05-26)


### Bug fixes

* **security:** verify TLS hostnames by default; insecure mode opt-in ([#19](https://github.com/pelotech/keycloak-scim/issues/19)) ([4c35852](https://github.com/pelotech/keycloak-scim/commit/4c35852e4ddaa1e43ed594ea7eb8a46c96c32ca8))


### Documentation

* tighten ImageVolume install + add troubleshooting ([#20](https://github.com/pelotech/keycloak-scim/issues/20)) ([1011a71](https://github.com/pelotech/keycloak-scim/commit/1011a71ebd4713fed14107c3744a9f8a06a6ed8e))

## [1.0.0](https://github.com/pelotech/keycloak-scim/compare/v1.0.0-rc.1...v1.0.0) (2026-05-26)


### Build

* **release:** consolidate release-please + OCI build into one workflow ([#16](https://github.com/pelotech/keycloak-scim/issues/16)) ([925a84c](https://github.com/pelotech/keycloak-scim/commit/925a84cb0d0e1f09cf9005ada1beab5bbfbf5b49))
* **release:** drop unused QEMU setup step + promote to 1.0.0 ([#18](https://github.com/pelotech/keycloak-scim/issues/18)) ([d6dd3e3](https://github.com/pelotech/keycloak-scim/commit/d6dd3e39126ee6b31ea95b86127b2e3cf32e08e4))

## [1.0.0-rc.1](https://github.com/pelotech/keycloak-scim/compare/v1.0.0-rc.0...v1.0.0-rc.1) (2026-05-25)


### Features

* **auth:** OAuth 2.0 client_credentials auth-mode for outbound SCIM ([#14](https://github.com/pelotech/keycloak-scim/issues/14)) ([452d986](https://github.com/pelotech/keycloak-scim/commit/452d9863d68ed5c08a55da411634adfd9400a8ed))
* **ldap:** propagate LDAP-federated users to SCIM on import ([#2](https://github.com/pelotech/keycloak-scim/issues/2)) ([fc2eee1](https://github.com/pelotech/keycloak-scim/commit/fc2eee1cc5b35d78075247a7c56b161efe9b0ce5))
* **reconcile:** LDAP-deletion reconciler with timestamp ([#3](https://github.com/pelotech/keycloak-scim/issues/3)) ([8f037a0](https://github.com/pelotech/keycloak-scim/commit/8f037a03a96b0845ca93d90c451cdef7f28b00b2))


### Bug fixes

* **deps:** update dependency com.google.guava:guava to v31.1-jre ([2b4c006](https://github.com/pelotech/keycloak-scim/commit/2b4c00630b3c6a3c5fba4d8cc0ea9e4ccfd63f4a))
* **deps:** update dependency de.captaingoldfish:scim-sdk-client to v1.21.1 ([2f4b805](https://github.com/pelotech/keycloak-scim/commit/2f4b8058d79050e0c6d1a36226f50c4f128f9c3c))
* **deps:** update dependency de.captaingoldfish:scim-sdk-client to v1.22.0 ([f4dccee](https://github.com/pelotech/keycloak-scim/commit/f4dccee7fdd82abbb6a33c7d86a4b89da39e46f9))
* **deps:** update dependency de.captaingoldfish:scim-sdk-client to v1.23.0 ([d2c6989](https://github.com/pelotech/keycloak-scim/commit/d2c69894850bde4aa8c10a216ac2f65f0344ad0e))
* **deps:** update dependency de.captaingoldfish:scim-sdk-client to v1.24.0 ([1fbd78d](https://github.com/pelotech/keycloak-scim/commit/1fbd78d807535445403a0c540abdeab5a274730d))
* **deps:** update dependency de.captaingoldfish:scim-sdk-client to v1.25.0 ([41ec231](https://github.com/pelotech/keycloak-scim/commit/41ec2319faa86ef584365eddd3012a0c59300a09))
* **deps:** update dependency de.captaingoldfish:scim-sdk-client to v1.25.1 ([c97abf0](https://github.com/pelotech/keycloak-scim/commit/c97abf08dcd3784d8e6b5dadcd7057862ba595af))
* **deps:** update dependency de.captaingoldfish:scim-sdk-common to v1.21.1 ([b802031](https://github.com/pelotech/keycloak-scim/commit/b80203134bbbea3ea40e26d5383f1d7ddc0aef38))
* **deps:** update dependency de.captaingoldfish:scim-sdk-common to v1.22.0 ([6b84aa5](https://github.com/pelotech/keycloak-scim/commit/6b84aa5ea708287c408c2e2a5c474bc3ca360882))
* **deps:** update dependency de.captaingoldfish:scim-sdk-common to v1.23.0 ([705945f](https://github.com/pelotech/keycloak-scim/commit/705945fcf4af0aca3c6b371aeb1c33753b6524e5))
* **deps:** update dependency de.captaingoldfish:scim-sdk-common to v1.24.0 ([8ae24d5](https://github.com/pelotech/keycloak-scim/commit/8ae24d53042b1a452a21a9cbf03004f958565c5c))
* **deps:** update dependency de.captaingoldfish:scim-sdk-common to v1.25.0 ([f1a38db](https://github.com/pelotech/keycloak-scim/commit/f1a38db07d030b2c0b60ad007ba4b1f1da87c0dd))
* **deps:** update dependency de.captaingoldfish:scim-sdk-common to v1.25.1 ([4cbca93](https://github.com/pelotech/keycloak-scim/commit/4cbca9329ac08fa20413af0744ca1ba7c1552050))
* **deps:** update dependency io.github.resilience4j:resilience4j-retry to v2 ([8b7377c](https://github.com/pelotech/keycloak-scim/commit/8b7377c728908b7159e0a231049b100ac7ca271b))
* **deps:** update dependency io.github.resilience4j:resilience4j-retry to v2 ([33b8dc9](https://github.com/pelotech/keycloak-scim/commit/33b8dc9a07f280bedb219833ff4f27be184b75aa))
* **deps:** update dependency jakarta.persistence:jakarta.persistence-api to v3.2.0 ([1e9e25e](https://github.com/pelotech/keycloak-scim/commit/1e9e25ebb9682e51a3bab7b8f15567cd051d5975))
* **deps:** update dependency jakarta.ws.rs:jakarta.ws.rs-api to v4 ([eb0c06d](https://github.com/pelotech/keycloak-scim/commit/eb0c06d3c69f53166880da91c4dfb4e2d008ec12))
* **deps:** update dependency jakarta.ws.rs:jakarta.ws.rs-api to v4 ([74814ab](https://github.com/pelotech/keycloak-scim/commit/74814abdb0e438ab2613dd25ac20c0642858a33e))
* **deps:** update dependency org.apache.commons:commons-lang3 to v3.15.0 ([a1d5027](https://github.com/pelotech/keycloak-scim/commit/a1d5027fd4e9a30f479fc25ce9160f38bafac3a2))
* **deps:** update dependency org.apache.commons:commons-lang3 to v3.16.0 ([69a8310](https://github.com/pelotech/keycloak-scim/commit/69a83108cf39df6fb9d929f8d015eb483d1b24f0))
* **deps:** update dependency org.apache.commons:commons-lang3 to v3.17.0 ([41f24c6](https://github.com/pelotech/keycloak-scim/commit/41f24c6925b87f54b293e12a53748bc98e04d2fc))
* **deps:** update dependency org.apache.commons:commons-lang3 to v3.18.0 [security] ([#166](https://github.com/pelotech/keycloak-scim/issues/166)) ([eec8ecd](https://github.com/pelotech/keycloak-scim/commit/eec8ecd14971886f0d00f3dc688b587c3002f252))
* **deps:** update dependency org.keycloak:keycloak-core to v20.0.5 ([a7d99cf](https://github.com/pelotech/keycloak-scim/commit/a7d99cf299de68ed3e508352ff5f92f026e554de))
* **deps:** update dependency org.keycloak:keycloak-core to v23 ([d64a5b8](https://github.com/pelotech/keycloak-scim/commit/d64a5b878a1250fa6b45febfecc9f1aa70aef3ec))
* **deps:** update dependency org.keycloak:keycloak-core to v23 ([728ae75](https://github.com/pelotech/keycloak-scim/commit/728ae7524a2285c6885badfc9ca029557ba60c9e))
* **deps:** update dependency org.keycloak:keycloak-core to v23.0.6 ([b3d29d3](https://github.com/pelotech/keycloak-scim/commit/b3d29d36ca5da5d6ba83258a5ebc8250cb088241))
* **deps:** update dependency org.keycloak:keycloak-core to v23.0.7 ([86b4fe8](https://github.com/pelotech/keycloak-scim/commit/86b4fe8621ded98dc531587d8c5800e340b41a06))
* **deps:** update dependency org.keycloak:keycloak-core to v24 ([40a16bb](https://github.com/pelotech/keycloak-scim/commit/40a16bb62cf7b987897976b712130aded0794110))
* **deps:** update dependency org.keycloak:keycloak-core to v24 ([ddf21bf](https://github.com/pelotech/keycloak-scim/commit/ddf21bfb4f4d1e826a4c2165a2be87430d7e5be4))
* **deps:** update dependency org.keycloak:keycloak-core to v24.0.2 ([7171232](https://github.com/pelotech/keycloak-scim/commit/7171232721b872637b06bdb97c503457bf02cd6e))
* **deps:** update dependency org.keycloak:keycloak-core to v24.0.3 ([573ffd3](https://github.com/pelotech/keycloak-scim/commit/573ffd33f7a0d76274a6984f72f5127adacfc5b8))
* **deps:** update dependency org.keycloak:keycloak-core to v24.0.4 ([03ed008](https://github.com/pelotech/keycloak-scim/commit/03ed0080d8b12250dfadafe633fd6fcd38494767))
* **deps:** update dependency org.keycloak:keycloak-core to v24.0.5 ([ebc0233](https://github.com/pelotech/keycloak-scim/commit/ebc02336c4fa412f13b5a2cf690fbb33f67886cc))
* **deps:** update dependency org.keycloak:keycloak-core to v25 ([2810cbf](https://github.com/pelotech/keycloak-scim/commit/2810cbf1af8e3c0089881fbe856d1e0d2f719a75))
* **deps:** update dependency org.keycloak:keycloak-core to v25 ([f47ffda](https://github.com/pelotech/keycloak-scim/commit/f47ffdae474025d6933e2d93e439eb9b0d7f2958))
* **deps:** update dependency org.keycloak:keycloak-core to v25.0.4 ([354e3b1](https://github.com/pelotech/keycloak-scim/commit/354e3b1cc3b0c456f09421e7b9644f416c69ac3f))
* **deps:** update dependency org.keycloak:keycloak-core to v25.0.5 ([686d458](https://github.com/pelotech/keycloak-scim/commit/686d45889a112805a02872b5039abe42fc52a1b6))
* **deps:** update dependency org.keycloak:keycloak-core to v25.0.6 ([7709c3c](https://github.com/pelotech/keycloak-scim/commit/7709c3cf989a6e702252607895240e13202da0a0))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v20.0.5 ([cb32a77](https://github.com/pelotech/keycloak-scim/commit/cb32a77f2dc89b0ec8a0c2b19cb2eae1496ac635))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v23 ([2293010](https://github.com/pelotech/keycloak-scim/commit/22930106aad76886d12d395f08f6e7e7f51c8d62))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v23 ([3681940](https://github.com/pelotech/keycloak-scim/commit/3681940b89e731e2c883bd9249f89a0f36d5500c))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v23.0.6 ([57e3db0](https://github.com/pelotech/keycloak-scim/commit/57e3db03d19e55859f7ad6bc7c47755000830677))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v23.0.7 ([fcc4159](https://github.com/pelotech/keycloak-scim/commit/fcc4159e5e6e136c8916c4f239bc04938bbb1274))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v24 ([07b25cb](https://github.com/pelotech/keycloak-scim/commit/07b25cb55324bcb728d47f66797e7c1a94b62afe))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v24 ([c1ca225](https://github.com/pelotech/keycloak-scim/commit/c1ca225fb0fa791d264fb32b220063a9aeb4b4c9))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v24.0.2 ([645f66c](https://github.com/pelotech/keycloak-scim/commit/645f66c5c4d1523404a795d4011e2884ecee22bd))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v24.0.3 ([5b2fdc7](https://github.com/pelotech/keycloak-scim/commit/5b2fdc7fb6b15448c303d86f5f25101d9eaba4c1))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v24.0.4 ([b9e9bff](https://github.com/pelotech/keycloak-scim/commit/b9e9bffe8815e777e91657dae85e9be3b1c29c51))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v24.0.5 ([9ab0ba4](https://github.com/pelotech/keycloak-scim/commit/9ab0ba4e3649808e22043aa24dc10b9fa6283ff9))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v25 ([70b0e0c](https://github.com/pelotech/keycloak-scim/commit/70b0e0c3097eff47b611e90184cbf08f1bba142b))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v25 ([3ca3adb](https://github.com/pelotech/keycloak-scim/commit/3ca3adba2eaced63cd3c6af298bd22c315d27e5f))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v25.0.4 ([465164d](https://github.com/pelotech/keycloak-scim/commit/465164dbbf1167d8b6b867324bdeca9a4dfbb075))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v25.0.5 ([aca1743](https://github.com/pelotech/keycloak-scim/commit/aca1743d6801620703e4e76c1224039bddf1d5d8))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v25.0.6 ([37ab7d5](https://github.com/pelotech/keycloak-scim/commit/37ab7d5a3864299498f7b197d46c34d52352a40e))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v23.0.6 ([f69179f](https://github.com/pelotech/keycloak-scim/commit/f69179ff2d77152fd093c174157d74baa9621a18))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v23.0.7 ([1e7181b](https://github.com/pelotech/keycloak-scim/commit/1e7181b589dd6203141c8f0c4590c84647c26d34))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v24 ([4ec6820](https://github.com/pelotech/keycloak-scim/commit/4ec6820d01c682a9a59d960cfa89a63ec52a11cf))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v24 ([ac48acb](https://github.com/pelotech/keycloak-scim/commit/ac48acb3f7249c5b029d094fce7db1b697b10401))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v24.0.2 ([d1c39b0](https://github.com/pelotech/keycloak-scim/commit/d1c39b0db0f5ea141778fc8b38a5f3459a4496a5))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v24.0.3 ([c1bdb89](https://github.com/pelotech/keycloak-scim/commit/c1bdb8956df90d03dd51a15310e1bcabfc84417e))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v24.0.4 ([51b6e3a](https://github.com/pelotech/keycloak-scim/commit/51b6e3a9345d041ecd434c7252af4c31699d2126))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v24.0.5 ([a01724b](https://github.com/pelotech/keycloak-scim/commit/a01724b88446289c793a1a1870d99cfddc96f1a9))
* **deps:** update dependency org.keycloak:keycloak-model-legacy-private to v23.0.6 ([8b27b7c](https://github.com/pelotech/keycloak-scim/commit/8b27b7cd4d6e418321794f1823b86f93c8fafbf6))
* **deps:** update dependency org.keycloak:keycloak-model-legacy-private to v23.0.7 ([a5435dc](https://github.com/pelotech/keycloak-scim/commit/a5435dcc76b46ee889d40ee8e9c617c0b13b6ed1))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v20.0.5 ([3b795e7](https://github.com/pelotech/keycloak-scim/commit/3b795e71fc6253f615adda30d0e8627d30a17064))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v23 ([20032be](https://github.com/pelotech/keycloak-scim/commit/20032be2cad44b0cfac668d2021d62e071e4b347))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v23 ([d7c07f5](https://github.com/pelotech/keycloak-scim/commit/d7c07f566fe4b5edb190dd0909ab0276e0f38f59))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v23.0.6 ([0eb7fc4](https://github.com/pelotech/keycloak-scim/commit/0eb7fc43d4581f2b887a1f63d316384bc382e8fb))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v23.0.7 ([960e85a](https://github.com/pelotech/keycloak-scim/commit/960e85aac9d533dddac372eb9545ca648c8d2970))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v24 ([0e35c41](https://github.com/pelotech/keycloak-scim/commit/0e35c41d2f1cc8c603639286e74ae4724833249a))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v24 ([b3c4d33](https://github.com/pelotech/keycloak-scim/commit/b3c4d33856f35e4cbe550d4df1c26762b5b7eeff))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v24.0.2 ([fb84456](https://github.com/pelotech/keycloak-scim/commit/fb84456c19507ee3c12ae6e39ba9f3234604ee80))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v24.0.3 ([382b28a](https://github.com/pelotech/keycloak-scim/commit/382b28a47524aecec3b37d05635673d342f00dbd))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v24.0.4 ([47ab758](https://github.com/pelotech/keycloak-scim/commit/47ab758320901092846290109900716782f935bf))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v24.0.5 ([386caa0](https://github.com/pelotech/keycloak-scim/commit/386caa04be05a8e482f4081f21444ae4102b9d46))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v25 ([4aef5cd](https://github.com/pelotech/keycloak-scim/commit/4aef5cdf9bf053f6fdb5d1e73c4a3a4d664e908b))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v25 ([1b805e4](https://github.com/pelotech/keycloak-scim/commit/1b805e4ae52065b729bd0a825c57968f3f3f2e10))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v25.0.4 ([62e32f1](https://github.com/pelotech/keycloak-scim/commit/62e32f188ac3ba2e3a7b67b9b55bca92746897dc))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v25.0.5 ([f1df820](https://github.com/pelotech/keycloak-scim/commit/f1df820805282d346f7c91d3bc649c9fc9fe8ff2))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v25.0.6 ([d437b4b](https://github.com/pelotech/keycloak-scim/commit/d437b4b8cfb06df85380caea2ff9ded1453af6b8))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v20.0.5 ([4180bbc](https://github.com/pelotech/keycloak-scim/commit/4180bbcd1b7ffaf0bfb81af84a710f49ece1340c))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v23 ([9e71516](https://github.com/pelotech/keycloak-scim/commit/9e715169cd932acab576987751574bc35f3c307c))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v23 ([e4725af](https://github.com/pelotech/keycloak-scim/commit/e4725af32d62accf5579fa98541394cf9f4b1f62))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v23.0.6 ([7267b3d](https://github.com/pelotech/keycloak-scim/commit/7267b3d84ad0f71881bbd13e7bec0d366ecf5ac4))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v23.0.7 ([04324e6](https://github.com/pelotech/keycloak-scim/commit/04324e619833e986542d39c586db7d6d20cf4861))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v24 ([b0f0643](https://github.com/pelotech/keycloak-scim/commit/b0f0643e34625e611f2dd80b79460dcd2d3412c1))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v24 ([6173ac5](https://github.com/pelotech/keycloak-scim/commit/6173ac550e8e65d007eaa8498385686d685a5215))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v24.0.2 ([b08129c](https://github.com/pelotech/keycloak-scim/commit/b08129c7f28e5f0562a7d79b0250347a8a4a210e))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v24.0.3 ([2891e4f](https://github.com/pelotech/keycloak-scim/commit/2891e4f9b2c146529ccdbb57bf25047dcba6bf8f))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v24.0.4 ([5c99964](https://github.com/pelotech/keycloak-scim/commit/5c999642fffb247994610ad91a236cec2378b35f))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v24.0.5 ([12a05c0](https://github.com/pelotech/keycloak-scim/commit/12a05c015f2690b35c9b424a69c3c7a385b3bca9))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v25 ([2256e1f](https://github.com/pelotech/keycloak-scim/commit/2256e1ff737daf7201011724a440f775d9fd5052))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v25 ([9e2b5b4](https://github.com/pelotech/keycloak-scim/commit/9e2b5b4ff2b33dde9e7179f3d3ce213773991ce5))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v25.0.4 ([32912a8](https://github.com/pelotech/keycloak-scim/commit/32912a8c099bd6d3a2fa0a475087144c9660c4ef))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v25.0.5 ([d27ff41](https://github.com/pelotech/keycloak-scim/commit/d27ff41e0cae76d7591813f4d48940f25b0da6f2))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v25.0.6 ([eee1920](https://github.com/pelotech/keycloak-scim/commit/eee19205866ff5c325961a497863cb0649c67551))
* **deps:** update dependency org.keycloak:keycloak-services to v20.0.5 ([d9a9ecb](https://github.com/pelotech/keycloak-scim/commit/d9a9ecb1154e09393b51aa28d40708b9dab815d6))
* **deps:** update dependency org.keycloak:keycloak-services to v23 ([1ff17fc](https://github.com/pelotech/keycloak-scim/commit/1ff17fc31eb247fbff52292cf5ec75f87f0edab2))
* **deps:** update dependency org.keycloak:keycloak-services to v23 ([9fa6e29](https://github.com/pelotech/keycloak-scim/commit/9fa6e295e02e23a2b4ea39c09312a2701386c416))
* **deps:** update dependency org.keycloak:keycloak-services to v23.0.6 ([1b7f3a5](https://github.com/pelotech/keycloak-scim/commit/1b7f3a5e0b7684c78de6e3e3fb0580fba058acb4))
* **deps:** update dependency org.keycloak:keycloak-services to v23.0.7 ([711164d](https://github.com/pelotech/keycloak-scim/commit/711164d033bdb40056efd5616e0403608030051e))
* **deps:** update dependency org.keycloak:keycloak-services to v24 ([a107009](https://github.com/pelotech/keycloak-scim/commit/a107009b576e69b4e8a710bfe9e5086a6a912274))
* **deps:** update dependency org.keycloak:keycloak-services to v24 ([2616ec7](https://github.com/pelotech/keycloak-scim/commit/2616ec7e934a125073b2e0feb329416c146c528b))
* **deps:** update dependency org.keycloak:keycloak-services to v24.0.2 ([68e2c87](https://github.com/pelotech/keycloak-scim/commit/68e2c875c2493301784e2adf4ecb871ff144100f))
* **deps:** update dependency org.keycloak:keycloak-services to v24.0.3 ([11448db](https://github.com/pelotech/keycloak-scim/commit/11448dbeb23159ad9bb47f2b159a19748bbe8e73))
* **deps:** update dependency org.keycloak:keycloak-services to v24.0.4 ([bbe6b58](https://github.com/pelotech/keycloak-scim/commit/bbe6b585b554a900cbeaf90baba6c010680c10e5))
* **deps:** update dependency org.keycloak:keycloak-services to v24.0.5 ([65d7ca7](https://github.com/pelotech/keycloak-scim/commit/65d7ca7a19211cd87980145855c4db6733c89fdf))
* **deps:** update dependency org.keycloak:keycloak-services to v25 ([de1a726](https://github.com/pelotech/keycloak-scim/commit/de1a72632d4b641af795562b78416d01949f911c))
* **deps:** update dependency org.keycloak:keycloak-services to v25 ([7a60253](https://github.com/pelotech/keycloak-scim/commit/7a602535fe8ad1dbc72765e0cfe711ecfe371389))
* **deps:** update dependency org.keycloak:keycloak-services to v25.0.4 ([663cf28](https://github.com/pelotech/keycloak-scim/commit/663cf28f0b4972234f6994d1349af4d02e7a858f))
* **deps:** update dependency org.keycloak:keycloak-services to v25.0.5 ([55cb26c](https://github.com/pelotech/keycloak-scim/commit/55cb26ca2544681b5caf10c7f8c2a6d64b1d8843))
* **deps:** update dependency org.keycloak:keycloak-services to v25.0.6 ([2e40684](https://github.com/pelotech/keycloak-scim/commit/2e40684529b9d17cc72eb7d860bb23d038467d7e))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.10.0 ([3df7103](https://github.com/pelotech/keycloak-scim/commit/3df7103bc31bd7ef7028ddf1dcfad7330bc1c9eb))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.11.0 ([b1089e0](https://github.com/pelotech/keycloak-scim/commit/b1089e085b118a41079603208a16ace9e0b099c4))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.11.1 ([b7ef454](https://github.com/pelotech/keycloak-scim/commit/b7ef454bc14277aa11e882f7984fcd5da6385ed2))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.12.0 ([42fb538](https://github.com/pelotech/keycloak-scim/commit/42fb538169a32664cf4991de148f489a9446b69c))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.13.2 ([9f12576](https://github.com/pelotech/keycloak-scim/commit/9f125763d96258b678c26fa039a59929224ce5e1))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.14.0 ([8707270](https://github.com/pelotech/keycloak-scim/commit/8707270fd64d16749c1561be275aa0cc1b9b047b))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.15.0 ([733005e](https://github.com/pelotech/keycloak-scim/commit/733005efa379fc88f8dfae4a59596ea6067bc087))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.16.0 ([c516667](https://github.com/pelotech/keycloak-scim/commit/c5166672242d024ed8c707f989c9ead3256ece54))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.17.0 ([b947704](https://github.com/pelotech/keycloak-scim/commit/b94770425a4a4778df1021dc0992c29c1d45a217))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.18.0 ([422a633](https://github.com/pelotech/keycloak-scim/commit/422a6335459154d1413b9243500a7051f48bec10))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.19.0 ([a417a54](https://github.com/pelotech/keycloak-scim/commit/a417a545fc10d53e6539418608135ae6e14adc4b))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.20.0 ([099fbe8](https://github.com/pelotech/keycloak-scim/commit/099fbe8321a182f30be6ea2c8e90d6e4ead4e907))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.6.4 ([0a82b9a](https://github.com/pelotech/keycloak-scim/commit/0a82b9a79042aa6f380952c837c83fa8afad01aa))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.7.1 ([48f8ce5](https://github.com/pelotech/keycloak-scim/commit/48f8ce57414275d5182c1ec3d5d4a10924bba084))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.8.0 ([ede0f52](https://github.com/pelotech/keycloak-scim/commit/ede0f5261607bdd31830bc1a3308d4d4b570c323))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.8.1 ([11f3ad1](https://github.com/pelotech/keycloak-scim/commit/11f3ad12d3dc6520a05194458f4df05ff7fd19bd))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.9.0 ([65f7a27](https://github.com/pelotech/keycloak-scim/commit/65f7a27f568eb01b1e97216fc70ed322cde52c44))
* don't create entity with empty username ([bd39b29](https://github.com/pelotech/keycloak-scim/commit/bd39b294221a87060aef2d9ad367b00ea27b7443))
* don't print expected exception ([6649cc4](https://github.com/pelotech/keycloak-scim/commit/6649cc430d5f98a2b43f16db41a5113a50c6cf3c))
* format put/delete paths correctly ([1e8d57f](https://github.com/pelotech/keycloak-scim/commit/1e8d57f7010a27ab3da950b91026c850520e3845))
* format put/delete paths correctly ([9da24dd](https://github.com/pelotech/keycloak-scim/commit/9da24ddf3faee51006847d27ef837e3cc9eb3af9)), closes [#132](https://github.com/pelotech/keycloak-scim/issues/132)
* handle emty username & email during sync ([30e1df9](https://github.com/pelotech/keycloak-scim/commit/30e1df99cc184f19c4b06f014b7b66c14bd43cc6))


### Build

* Gradle 8 + Kotlin DSL + Java 21 + `inkules` port ([19956bb](https://github.com/pelotech/keycloak-scim/commit/19956bbad0973d31af12001a2ded3bd9a07f97c2))
* **release:** OCI image packaging for K8s ImageVolume use ([#4](https://github.com/pelotech/keycloak-scim/issues/4)) ([9333530](https://github.com/pelotech/keycloak-scim/commit/9333530d4b49bcf97475e937dfd699a156b82005))


### Documentation

* add LDAP federation design doc; tweak `README` wording ([66601ba](https://github.com/pelotech/keycloak-scim/commit/66601ba47d3b70243433c00ea3cc63a23dc804d9))
* add releasing runbook ([9333530](https://github.com/pelotech/keycloak-scim/commit/9333530d4b49bcf97475e937dfd699a156b82005))
* **auth:** add OAuth 2.0 client_credentials design spec ([0af7ff6](https://github.com/pelotech/keycloak-scim/commit/0af7ff6175cf11a4d462da50b08dff625172165c))
* **auth:** add OAuth 2.0 client_credentials implementation plan ([f6dd3d0](https://github.com/pelotech/keycloak-scim/commit/f6dd3d02ebd3acb64196dd95b44145752070f81e))


### Chores

* kick off 1.0.0-rc.1 release ([07bf09f](https://github.com/pelotech/keycloak-scim/commit/07bf09f5460e12161333ed259dead4abce464db5))
* kick off release pipeline dry run (`-rc.0`) ([#8](https://github.com/pelotech/keycloak-scim/issues/8)) ([34989ef](https://github.com/pelotech/keycloak-scim/commit/34989ef1e35d336414ac76078560f2e09098d5d4))

## [1.0.0-rc.0](https://github.com/pelotech/keycloak-scim/compare/v1.0.0-rc.0...v1.0.0-rc.0) (2026-05-25)


### Features

* **ldap:** propagate LDAP-federated users to SCIM on import ([#2](https://github.com/pelotech/keycloak-scim/issues/2)) ([fc2eee1](https://github.com/pelotech/keycloak-scim/commit/fc2eee1cc5b35d78075247a7c56b161efe9b0ce5))
* **reconcile:** LDAP-deletion reconciler with timestamp ([#3](https://github.com/pelotech/keycloak-scim/issues/3)) ([8f037a0](https://github.com/pelotech/keycloak-scim/commit/8f037a03a96b0845ca93d90c451cdef7f28b00b2))


### Bug fixes

* **deps:** update dependency com.google.guava:guava to v31.1-jre ([2b4c006](https://github.com/pelotech/keycloak-scim/commit/2b4c00630b3c6a3c5fba4d8cc0ea9e4ccfd63f4a))
* **deps:** update dependency de.captaingoldfish:scim-sdk-client to v1.21.1 ([2f4b805](https://github.com/pelotech/keycloak-scim/commit/2f4b8058d79050e0c6d1a36226f50c4f128f9c3c))
* **deps:** update dependency de.captaingoldfish:scim-sdk-client to v1.22.0 ([f4dccee](https://github.com/pelotech/keycloak-scim/commit/f4dccee7fdd82abbb6a33c7d86a4b89da39e46f9))
* **deps:** update dependency de.captaingoldfish:scim-sdk-client to v1.23.0 ([d2c6989](https://github.com/pelotech/keycloak-scim/commit/d2c69894850bde4aa8c10a216ac2f65f0344ad0e))
* **deps:** update dependency de.captaingoldfish:scim-sdk-client to v1.24.0 ([1fbd78d](https://github.com/pelotech/keycloak-scim/commit/1fbd78d807535445403a0c540abdeab5a274730d))
* **deps:** update dependency de.captaingoldfish:scim-sdk-client to v1.25.0 ([41ec231](https://github.com/pelotech/keycloak-scim/commit/41ec2319faa86ef584365eddd3012a0c59300a09))
* **deps:** update dependency de.captaingoldfish:scim-sdk-client to v1.25.1 ([c97abf0](https://github.com/pelotech/keycloak-scim/commit/c97abf08dcd3784d8e6b5dadcd7057862ba595af))
* **deps:** update dependency de.captaingoldfish:scim-sdk-common to v1.21.1 ([b802031](https://github.com/pelotech/keycloak-scim/commit/b80203134bbbea3ea40e26d5383f1d7ddc0aef38))
* **deps:** update dependency de.captaingoldfish:scim-sdk-common to v1.22.0 ([6b84aa5](https://github.com/pelotech/keycloak-scim/commit/6b84aa5ea708287c408c2e2a5c474bc3ca360882))
* **deps:** update dependency de.captaingoldfish:scim-sdk-common to v1.23.0 ([705945f](https://github.com/pelotech/keycloak-scim/commit/705945fcf4af0aca3c6b371aeb1c33753b6524e5))
* **deps:** update dependency de.captaingoldfish:scim-sdk-common to v1.24.0 ([8ae24d5](https://github.com/pelotech/keycloak-scim/commit/8ae24d53042b1a452a21a9cbf03004f958565c5c))
* **deps:** update dependency de.captaingoldfish:scim-sdk-common to v1.25.0 ([f1a38db](https://github.com/pelotech/keycloak-scim/commit/f1a38db07d030b2c0b60ad007ba4b1f1da87c0dd))
* **deps:** update dependency de.captaingoldfish:scim-sdk-common to v1.25.1 ([4cbca93](https://github.com/pelotech/keycloak-scim/commit/4cbca9329ac08fa20413af0744ca1ba7c1552050))
* **deps:** update dependency io.github.resilience4j:resilience4j-retry to v2 ([8b7377c](https://github.com/pelotech/keycloak-scim/commit/8b7377c728908b7159e0a231049b100ac7ca271b))
* **deps:** update dependency io.github.resilience4j:resilience4j-retry to v2 ([33b8dc9](https://github.com/pelotech/keycloak-scim/commit/33b8dc9a07f280bedb219833ff4f27be184b75aa))
* **deps:** update dependency jakarta.persistence:jakarta.persistence-api to v3.2.0 ([1e9e25e](https://github.com/pelotech/keycloak-scim/commit/1e9e25ebb9682e51a3bab7b8f15567cd051d5975))
* **deps:** update dependency jakarta.ws.rs:jakarta.ws.rs-api to v4 ([eb0c06d](https://github.com/pelotech/keycloak-scim/commit/eb0c06d3c69f53166880da91c4dfb4e2d008ec12))
* **deps:** update dependency jakarta.ws.rs:jakarta.ws.rs-api to v4 ([74814ab](https://github.com/pelotech/keycloak-scim/commit/74814abdb0e438ab2613dd25ac20c0642858a33e))
* **deps:** update dependency org.apache.commons:commons-lang3 to v3.15.0 ([a1d5027](https://github.com/pelotech/keycloak-scim/commit/a1d5027fd4e9a30f479fc25ce9160f38bafac3a2))
* **deps:** update dependency org.apache.commons:commons-lang3 to v3.16.0 ([69a8310](https://github.com/pelotech/keycloak-scim/commit/69a83108cf39df6fb9d929f8d015eb483d1b24f0))
* **deps:** update dependency org.apache.commons:commons-lang3 to v3.17.0 ([41f24c6](https://github.com/pelotech/keycloak-scim/commit/41f24c6925b87f54b293e12a53748bc98e04d2fc))
* **deps:** update dependency org.apache.commons:commons-lang3 to v3.18.0 [security] ([#166](https://github.com/pelotech/keycloak-scim/issues/166)) ([eec8ecd](https://github.com/pelotech/keycloak-scim/commit/eec8ecd14971886f0d00f3dc688b587c3002f252))
* **deps:** update dependency org.keycloak:keycloak-core to v20.0.5 ([a7d99cf](https://github.com/pelotech/keycloak-scim/commit/a7d99cf299de68ed3e508352ff5f92f026e554de))
* **deps:** update dependency org.keycloak:keycloak-core to v23 ([d64a5b8](https://github.com/pelotech/keycloak-scim/commit/d64a5b878a1250fa6b45febfecc9f1aa70aef3ec))
* **deps:** update dependency org.keycloak:keycloak-core to v23 ([728ae75](https://github.com/pelotech/keycloak-scim/commit/728ae7524a2285c6885badfc9ca029557ba60c9e))
* **deps:** update dependency org.keycloak:keycloak-core to v23.0.6 ([b3d29d3](https://github.com/pelotech/keycloak-scim/commit/b3d29d36ca5da5d6ba83258a5ebc8250cb088241))
* **deps:** update dependency org.keycloak:keycloak-core to v23.0.7 ([86b4fe8](https://github.com/pelotech/keycloak-scim/commit/86b4fe8621ded98dc531587d8c5800e340b41a06))
* **deps:** update dependency org.keycloak:keycloak-core to v24 ([40a16bb](https://github.com/pelotech/keycloak-scim/commit/40a16bb62cf7b987897976b712130aded0794110))
* **deps:** update dependency org.keycloak:keycloak-core to v24 ([ddf21bf](https://github.com/pelotech/keycloak-scim/commit/ddf21bfb4f4d1e826a4c2165a2be87430d7e5be4))
* **deps:** update dependency org.keycloak:keycloak-core to v24.0.2 ([7171232](https://github.com/pelotech/keycloak-scim/commit/7171232721b872637b06bdb97c503457bf02cd6e))
* **deps:** update dependency org.keycloak:keycloak-core to v24.0.3 ([573ffd3](https://github.com/pelotech/keycloak-scim/commit/573ffd33f7a0d76274a6984f72f5127adacfc5b8))
* **deps:** update dependency org.keycloak:keycloak-core to v24.0.4 ([03ed008](https://github.com/pelotech/keycloak-scim/commit/03ed0080d8b12250dfadafe633fd6fcd38494767))
* **deps:** update dependency org.keycloak:keycloak-core to v24.0.5 ([ebc0233](https://github.com/pelotech/keycloak-scim/commit/ebc02336c4fa412f13b5a2cf690fbb33f67886cc))
* **deps:** update dependency org.keycloak:keycloak-core to v25 ([2810cbf](https://github.com/pelotech/keycloak-scim/commit/2810cbf1af8e3c0089881fbe856d1e0d2f719a75))
* **deps:** update dependency org.keycloak:keycloak-core to v25 ([f47ffda](https://github.com/pelotech/keycloak-scim/commit/f47ffdae474025d6933e2d93e439eb9b0d7f2958))
* **deps:** update dependency org.keycloak:keycloak-core to v25.0.4 ([354e3b1](https://github.com/pelotech/keycloak-scim/commit/354e3b1cc3b0c456f09421e7b9644f416c69ac3f))
* **deps:** update dependency org.keycloak:keycloak-core to v25.0.5 ([686d458](https://github.com/pelotech/keycloak-scim/commit/686d45889a112805a02872b5039abe42fc52a1b6))
* **deps:** update dependency org.keycloak:keycloak-core to v25.0.6 ([7709c3c](https://github.com/pelotech/keycloak-scim/commit/7709c3cf989a6e702252607895240e13202da0a0))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v20.0.5 ([cb32a77](https://github.com/pelotech/keycloak-scim/commit/cb32a77f2dc89b0ec8a0c2b19cb2eae1496ac635))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v23 ([2293010](https://github.com/pelotech/keycloak-scim/commit/22930106aad76886d12d395f08f6e7e7f51c8d62))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v23 ([3681940](https://github.com/pelotech/keycloak-scim/commit/3681940b89e731e2c883bd9249f89a0f36d5500c))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v23.0.6 ([57e3db0](https://github.com/pelotech/keycloak-scim/commit/57e3db03d19e55859f7ad6bc7c47755000830677))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v23.0.7 ([fcc4159](https://github.com/pelotech/keycloak-scim/commit/fcc4159e5e6e136c8916c4f239bc04938bbb1274))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v24 ([07b25cb](https://github.com/pelotech/keycloak-scim/commit/07b25cb55324bcb728d47f66797e7c1a94b62afe))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v24 ([c1ca225](https://github.com/pelotech/keycloak-scim/commit/c1ca225fb0fa791d264fb32b220063a9aeb4b4c9))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v24.0.2 ([645f66c](https://github.com/pelotech/keycloak-scim/commit/645f66c5c4d1523404a795d4011e2884ecee22bd))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v24.0.3 ([5b2fdc7](https://github.com/pelotech/keycloak-scim/commit/5b2fdc7fb6b15448c303d86f5f25101d9eaba4c1))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v24.0.4 ([b9e9bff](https://github.com/pelotech/keycloak-scim/commit/b9e9bffe8815e777e91657dae85e9be3b1c29c51))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v24.0.5 ([9ab0ba4](https://github.com/pelotech/keycloak-scim/commit/9ab0ba4e3649808e22043aa24dc10b9fa6283ff9))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v25 ([70b0e0c](https://github.com/pelotech/keycloak-scim/commit/70b0e0c3097eff47b611e90184cbf08f1bba142b))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v25 ([3ca3adb](https://github.com/pelotech/keycloak-scim/commit/3ca3adba2eaced63cd3c6af298bd22c315d27e5f))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v25.0.4 ([465164d](https://github.com/pelotech/keycloak-scim/commit/465164dbbf1167d8b6b867324bdeca9a4dfbb075))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v25.0.5 ([aca1743](https://github.com/pelotech/keycloak-scim/commit/aca1743d6801620703e4e76c1224039bddf1d5d8))
* **deps:** update dependency org.keycloak:keycloak-model-jpa to v25.0.6 ([37ab7d5](https://github.com/pelotech/keycloak-scim/commit/37ab7d5a3864299498f7b197d46c34d52352a40e))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v23.0.6 ([f69179f](https://github.com/pelotech/keycloak-scim/commit/f69179ff2d77152fd093c174157d74baa9621a18))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v23.0.7 ([1e7181b](https://github.com/pelotech/keycloak-scim/commit/1e7181b589dd6203141c8f0c4590c84647c26d34))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v24 ([4ec6820](https://github.com/pelotech/keycloak-scim/commit/4ec6820d01c682a9a59d960cfa89a63ec52a11cf))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v24 ([ac48acb](https://github.com/pelotech/keycloak-scim/commit/ac48acb3f7249c5b029d094fce7db1b697b10401))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v24.0.2 ([d1c39b0](https://github.com/pelotech/keycloak-scim/commit/d1c39b0db0f5ea141778fc8b38a5f3459a4496a5))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v24.0.3 ([c1bdb89](https://github.com/pelotech/keycloak-scim/commit/c1bdb8956df90d03dd51a15310e1bcabfc84417e))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v24.0.4 ([51b6e3a](https://github.com/pelotech/keycloak-scim/commit/51b6e3a9345d041ecd434c7252af4c31699d2126))
* **deps:** update dependency org.keycloak:keycloak-model-legacy to v24.0.5 ([a01724b](https://github.com/pelotech/keycloak-scim/commit/a01724b88446289c793a1a1870d99cfddc96f1a9))
* **deps:** update dependency org.keycloak:keycloak-model-legacy-private to v23.0.6 ([8b27b7c](https://github.com/pelotech/keycloak-scim/commit/8b27b7cd4d6e418321794f1823b86f93c8fafbf6))
* **deps:** update dependency org.keycloak:keycloak-model-legacy-private to v23.0.7 ([a5435dc](https://github.com/pelotech/keycloak-scim/commit/a5435dcc76b46ee889d40ee8e9c617c0b13b6ed1))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v20.0.5 ([3b795e7](https://github.com/pelotech/keycloak-scim/commit/3b795e71fc6253f615adda30d0e8627d30a17064))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v23 ([20032be](https://github.com/pelotech/keycloak-scim/commit/20032be2cad44b0cfac668d2021d62e071e4b347))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v23 ([d7c07f5](https://github.com/pelotech/keycloak-scim/commit/d7c07f566fe4b5edb190dd0909ab0276e0f38f59))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v23.0.6 ([0eb7fc4](https://github.com/pelotech/keycloak-scim/commit/0eb7fc43d4581f2b887a1f63d316384bc382e8fb))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v23.0.7 ([960e85a](https://github.com/pelotech/keycloak-scim/commit/960e85aac9d533dddac372eb9545ca648c8d2970))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v24 ([0e35c41](https://github.com/pelotech/keycloak-scim/commit/0e35c41d2f1cc8c603639286e74ae4724833249a))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v24 ([b3c4d33](https://github.com/pelotech/keycloak-scim/commit/b3c4d33856f35e4cbe550d4df1c26762b5b7eeff))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v24.0.2 ([fb84456](https://github.com/pelotech/keycloak-scim/commit/fb84456c19507ee3c12ae6e39ba9f3234604ee80))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v24.0.3 ([382b28a](https://github.com/pelotech/keycloak-scim/commit/382b28a47524aecec3b37d05635673d342f00dbd))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v24.0.4 ([47ab758](https://github.com/pelotech/keycloak-scim/commit/47ab758320901092846290109900716782f935bf))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v24.0.5 ([386caa0](https://github.com/pelotech/keycloak-scim/commit/386caa04be05a8e482f4081f21444ae4102b9d46))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v25 ([4aef5cd](https://github.com/pelotech/keycloak-scim/commit/4aef5cdf9bf053f6fdb5d1e73c4a3a4d664e908b))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v25 ([1b805e4](https://github.com/pelotech/keycloak-scim/commit/1b805e4ae52065b729bd0a825c57968f3f3f2e10))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v25.0.4 ([62e32f1](https://github.com/pelotech/keycloak-scim/commit/62e32f188ac3ba2e3a7b67b9b55bca92746897dc))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v25.0.5 ([f1df820](https://github.com/pelotech/keycloak-scim/commit/f1df820805282d346f7c91d3bc649c9fc9fe8ff2))
* **deps:** update dependency org.keycloak:keycloak-server-spi to v25.0.6 ([d437b4b](https://github.com/pelotech/keycloak-scim/commit/d437b4b8cfb06df85380caea2ff9ded1453af6b8))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v20.0.5 ([4180bbc](https://github.com/pelotech/keycloak-scim/commit/4180bbcd1b7ffaf0bfb81af84a710f49ece1340c))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v23 ([9e71516](https://github.com/pelotech/keycloak-scim/commit/9e715169cd932acab576987751574bc35f3c307c))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v23 ([e4725af](https://github.com/pelotech/keycloak-scim/commit/e4725af32d62accf5579fa98541394cf9f4b1f62))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v23.0.6 ([7267b3d](https://github.com/pelotech/keycloak-scim/commit/7267b3d84ad0f71881bbd13e7bec0d366ecf5ac4))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v23.0.7 ([04324e6](https://github.com/pelotech/keycloak-scim/commit/04324e619833e986542d39c586db7d6d20cf4861))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v24 ([b0f0643](https://github.com/pelotech/keycloak-scim/commit/b0f0643e34625e611f2dd80b79460dcd2d3412c1))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v24 ([6173ac5](https://github.com/pelotech/keycloak-scim/commit/6173ac550e8e65d007eaa8498385686d685a5215))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v24.0.2 ([b08129c](https://github.com/pelotech/keycloak-scim/commit/b08129c7f28e5f0562a7d79b0250347a8a4a210e))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v24.0.3 ([2891e4f](https://github.com/pelotech/keycloak-scim/commit/2891e4f9b2c146529ccdbb57bf25047dcba6bf8f))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v24.0.4 ([5c99964](https://github.com/pelotech/keycloak-scim/commit/5c999642fffb247994610ad91a236cec2378b35f))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v24.0.5 ([12a05c0](https://github.com/pelotech/keycloak-scim/commit/12a05c015f2690b35c9b424a69c3c7a385b3bca9))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v25 ([2256e1f](https://github.com/pelotech/keycloak-scim/commit/2256e1ff737daf7201011724a440f775d9fd5052))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v25 ([9e2b5b4](https://github.com/pelotech/keycloak-scim/commit/9e2b5b4ff2b33dde9e7179f3d3ce213773991ce5))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v25.0.4 ([32912a8](https://github.com/pelotech/keycloak-scim/commit/32912a8c099bd6d3a2fa0a475087144c9660c4ef))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v25.0.5 ([d27ff41](https://github.com/pelotech/keycloak-scim/commit/d27ff41e0cae76d7591813f4d48940f25b0da6f2))
* **deps:** update dependency org.keycloak:keycloak-server-spi-private to v25.0.6 ([eee1920](https://github.com/pelotech/keycloak-scim/commit/eee19205866ff5c325961a497863cb0649c67551))
* **deps:** update dependency org.keycloak:keycloak-services to v20.0.5 ([d9a9ecb](https://github.com/pelotech/keycloak-scim/commit/d9a9ecb1154e09393b51aa28d40708b9dab815d6))
* **deps:** update dependency org.keycloak:keycloak-services to v23 ([1ff17fc](https://github.com/pelotech/keycloak-scim/commit/1ff17fc31eb247fbff52292cf5ec75f87f0edab2))
* **deps:** update dependency org.keycloak:keycloak-services to v23 ([9fa6e29](https://github.com/pelotech/keycloak-scim/commit/9fa6e295e02e23a2b4ea39c09312a2701386c416))
* **deps:** update dependency org.keycloak:keycloak-services to v23.0.6 ([1b7f3a5](https://github.com/pelotech/keycloak-scim/commit/1b7f3a5e0b7684c78de6e3e3fb0580fba058acb4))
* **deps:** update dependency org.keycloak:keycloak-services to v23.0.7 ([711164d](https://github.com/pelotech/keycloak-scim/commit/711164d033bdb40056efd5616e0403608030051e))
* **deps:** update dependency org.keycloak:keycloak-services to v24 ([a107009](https://github.com/pelotech/keycloak-scim/commit/a107009b576e69b4e8a710bfe9e5086a6a912274))
* **deps:** update dependency org.keycloak:keycloak-services to v24 ([2616ec7](https://github.com/pelotech/keycloak-scim/commit/2616ec7e934a125073b2e0feb329416c146c528b))
* **deps:** update dependency org.keycloak:keycloak-services to v24.0.2 ([68e2c87](https://github.com/pelotech/keycloak-scim/commit/68e2c875c2493301784e2adf4ecb871ff144100f))
* **deps:** update dependency org.keycloak:keycloak-services to v24.0.3 ([11448db](https://github.com/pelotech/keycloak-scim/commit/11448dbeb23159ad9bb47f2b159a19748bbe8e73))
* **deps:** update dependency org.keycloak:keycloak-services to v24.0.4 ([bbe6b58](https://github.com/pelotech/keycloak-scim/commit/bbe6b585b554a900cbeaf90baba6c010680c10e5))
* **deps:** update dependency org.keycloak:keycloak-services to v24.0.5 ([65d7ca7](https://github.com/pelotech/keycloak-scim/commit/65d7ca7a19211cd87980145855c4db6733c89fdf))
* **deps:** update dependency org.keycloak:keycloak-services to v25 ([de1a726](https://github.com/pelotech/keycloak-scim/commit/de1a72632d4b641af795562b78416d01949f911c))
* **deps:** update dependency org.keycloak:keycloak-services to v25 ([7a60253](https://github.com/pelotech/keycloak-scim/commit/7a602535fe8ad1dbc72765e0cfe711ecfe371389))
* **deps:** update dependency org.keycloak:keycloak-services to v25.0.4 ([663cf28](https://github.com/pelotech/keycloak-scim/commit/663cf28f0b4972234f6994d1349af4d02e7a858f))
* **deps:** update dependency org.keycloak:keycloak-services to v25.0.5 ([55cb26c](https://github.com/pelotech/keycloak-scim/commit/55cb26ca2544681b5caf10c7f8c2a6d64b1d8843))
* **deps:** update dependency org.keycloak:keycloak-services to v25.0.6 ([2e40684](https://github.com/pelotech/keycloak-scim/commit/2e40684529b9d17cc72eb7d860bb23d038467d7e))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.10.0 ([3df7103](https://github.com/pelotech/keycloak-scim/commit/3df7103bc31bd7ef7028ddf1dcfad7330bc1c9eb))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.11.0 ([b1089e0](https://github.com/pelotech/keycloak-scim/commit/b1089e085b118a41079603208a16ace9e0b099c4))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.11.1 ([b7ef454](https://github.com/pelotech/keycloak-scim/commit/b7ef454bc14277aa11e882f7984fcd5da6385ed2))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.12.0 ([42fb538](https://github.com/pelotech/keycloak-scim/commit/42fb538169a32664cf4991de148f489a9446b69c))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.13.2 ([9f12576](https://github.com/pelotech/keycloak-scim/commit/9f125763d96258b678c26fa039a59929224ce5e1))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.14.0 ([8707270](https://github.com/pelotech/keycloak-scim/commit/8707270fd64d16749c1561be275aa0cc1b9b047b))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.15.0 ([733005e](https://github.com/pelotech/keycloak-scim/commit/733005efa379fc88f8dfae4a59596ea6067bc087))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.16.0 ([c516667](https://github.com/pelotech/keycloak-scim/commit/c5166672242d024ed8c707f989c9ead3256ece54))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.17.0 ([b947704](https://github.com/pelotech/keycloak-scim/commit/b94770425a4a4778df1021dc0992c29c1d45a217))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.18.0 ([422a633](https://github.com/pelotech/keycloak-scim/commit/422a6335459154d1413b9243500a7051f48bec10))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.19.0 ([a417a54](https://github.com/pelotech/keycloak-scim/commit/a417a545fc10d53e6539418608135ae6e14adc4b))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.20.0 ([099fbe8](https://github.com/pelotech/keycloak-scim/commit/099fbe8321a182f30be6ea2c8e90d6e4ead4e907))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.6.4 ([0a82b9a](https://github.com/pelotech/keycloak-scim/commit/0a82b9a79042aa6f380952c837c83fa8afad01aa))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.7.1 ([48f8ce5](https://github.com/pelotech/keycloak-scim/commit/48f8ce57414275d5182c1ec3d5d4a10924bba084))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.8.0 ([ede0f52](https://github.com/pelotech/keycloak-scim/commit/ede0f5261607bdd31830bc1a3308d4d4b570c323))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.8.1 ([11f3ad1](https://github.com/pelotech/keycloak-scim/commit/11f3ad12d3dc6520a05194458f4df05ff7fd19bd))
* **deps:** update dependency org.openrewrite.recipe:rewrite-recipe-bom to v2.9.0 ([65f7a27](https://github.com/pelotech/keycloak-scim/commit/65f7a27f568eb01b1e97216fc70ed322cde52c44))
* don't create entity with empty username ([bd39b29](https://github.com/pelotech/keycloak-scim/commit/bd39b294221a87060aef2d9ad367b00ea27b7443))
* don't print expected exception ([6649cc4](https://github.com/pelotech/keycloak-scim/commit/6649cc430d5f98a2b43f16db41a5113a50c6cf3c))
* format put/delete paths correctly ([1e8d57f](https://github.com/pelotech/keycloak-scim/commit/1e8d57f7010a27ab3da950b91026c850520e3845))
* format put/delete paths correctly ([9da24dd](https://github.com/pelotech/keycloak-scim/commit/9da24ddf3faee51006847d27ef837e3cc9eb3af9)), closes [#132](https://github.com/pelotech/keycloak-scim/issues/132)
* handle emty username & email during sync ([30e1df9](https://github.com/pelotech/keycloak-scim/commit/30e1df99cc184f19c4b06f014b7b66c14bd43cc6))


### Build

* Gradle 8 + Kotlin DSL + Java 21 + `inkules` port ([19956bb](https://github.com/pelotech/keycloak-scim/commit/19956bbad0973d31af12001a2ded3bd9a07f97c2))
* **release:** OCI image packaging for K8s ImageVolume use ([#4](https://github.com/pelotech/keycloak-scim/issues/4)) ([9333530](https://github.com/pelotech/keycloak-scim/commit/9333530d4b49bcf97475e937dfd699a156b82005))


### Documentation

* add LDAP federation design doc; tweak `README` wording ([66601ba](https://github.com/pelotech/keycloak-scim/commit/66601ba47d3b70243433c00ea3cc63a23dc804d9))
* add releasing runbook ([9333530](https://github.com/pelotech/keycloak-scim/commit/9333530d4b49bcf97475e937dfd699a156b82005))
* **auth:** add OAuth 2.0 client_credentials design spec ([0af7ff6](https://github.com/pelotech/keycloak-scim/commit/0af7ff6175cf11a4d462da50b08dff625172165c))
* **auth:** add OAuth 2.0 client_credentials implementation plan ([f6dd3d0](https://github.com/pelotech/keycloak-scim/commit/f6dd3d02ebd3acb64196dd95b44145752070f81e))


### Chores

* kick off release pipeline dry run (`-rc.0`) ([#8](https://github.com/pelotech/keycloak-scim/issues/8)) ([34989ef](https://github.com/pelotech/keycloak-scim/commit/34989ef1e35d336414ac76078560f2e09098d5d4))

## 1.0.0-rc.0 (2026-05-02)


### Features

* **ldap:** propagate LDAP-federated users to SCIM on import ([#2](https://github.com/pelotech/keycloak-scim/issues/2)) ([63d74aa](https://github.com/pelotech/keycloak-scim/commit/63d74aa8f0a4b10256571316d713ef2da5ebd8bc))
* **reconcile:** LDAP-deletion reconciler with timestamp ([#3](https://github.com/pelotech/keycloak-scim/issues/3)) ([f296661](https://github.com/pelotech/keycloak-scim/commit/f296661b8a3556e1aaf5221625dda9630fc43b34))


### Build

* Gradle 8 + Kotlin DSL + Java 21 + `inkules` port ([a3185f4](https://github.com/pelotech/keycloak-scim/commit/a3185f48562da15a91c940e222492ef0a7e9c0a0))
* **release:** OCI image packaging for K8s ImageVolume use ([#4](https://github.com/pelotech/keycloak-scim/issues/4)) ([ee2262c](https://github.com/pelotech/keycloak-scim/commit/ee2262c9558f1af200d52d0fbf90e2118541e631))


### Documentation

* add releasing runbook ([ee2262c](https://github.com/pelotech/keycloak-scim/commit/ee2262c9558f1af200d52d0fbf90e2118541e631))


### Chores

* kick off release pipeline dry run (`-rc.0`) ([#8](https://github.com/pelotech/keycloak-scim/issues/8)) ([f196d9a](https://github.com/pelotech/keycloak-scim/commit/f196d9ae5717de882e7ab3ad60caa4d22be9b582))
