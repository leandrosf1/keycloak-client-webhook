# ADMIN-UI.2A — protected recipient API homologation (Keycloak 26.7.4 / 26.8.2)

**Not yet executed in Keycloak/Oracle.** Feature branch only, `main` not changed. The existing Clients Webhook UI remains unchanged. Do not enable in production.

## Preconditions

- Isolated Keycloak homologation (start with **Windows 1** only) and a reviewed provider JAR with both-version CI PASS.
- Before replacing JAR, preserve a backup of the old version, deployed theme and Keycloak configuration. Run a normal provider build/restart and ensure exactly one active provider JAR.
- Test realm: `portal-acesso`. Use at least one separate second *test realm* to verify isolation. Ensure the same authenticated admin cannot access the second realm unless explicitly assigned to do so.
- Three principals for tests: (A) admin with `view-realm` and `manage-realm` on `portal-acesso`, (B) read-only `view-realm` admin, (C) no permission on `portal-acesso`.
- An administrator's access token must be obtained through the normal approved Keycloak Admin Console/API authentication workflow. **Never commit or paste bearer tokens, secrets, CPF, or real email addresses in GitHub evidence.**
- Enable **Admin Events -> Save events** in this test realm so the `UPDATE` event can actually be checked; enabling event recording is an explicit test prerequisite, not something this provider does automatically.

## Endpoints

Base path: `/admin/realms/portal-acesso/client-webhook-admin/recipients`

| Case | Principal/input | Expected |
| --- | --- | --- |
| GET empty | authorized reader | HTTP 200, `{"recipients":[]}` |
| PUT two recipients | authorized manager, `{"recipients":["admin1@example.org","admin2@example.org"]}` | HTTP 204 |
| GET after PUT | authorized reader | HTTP 200, two normalized addresses, response `Cache-Control: no-store` |
| PUT duplicate/case | authorized manager, same address repeated with mixed case | HTTP 204, one stored normalized address |
| PUT empty list | authorized manager, `{"recipients":[]}` | HTTP 204; subsequent GET returns empty |
| PUT malformed | authorized manager, invalid address or CR/LF | HTTP 400 and **unchanged** old configuration |
| PUT null/missing list | authorized manager | HTTP 400 and **unchanged** old configuration |
| GET unauthorized | account C | HTTP 403; no addresses leaked |
| PUT with view only | account B | HTTP 403; configuration unchanged |
| GET/PUT against unauthorized second realm | account without rights to that realm | HTTP 403; no cross-realm leakage or mutation |
| Restart after valid PUT | manager | recipients still persisted for portal-acesso only |
| Audit | Save Admin Events enabled | `UPDATE` on resource `CLIENT_WEBHOOK_ALERT_RECIPIENTS`, path points to endpoint; representation contains **counts only**, no addresses |

Use your approved REST client or browser's authenticated admin session to make requests. Restrict the API to an internal network/admin console exposure as for Keycloak's ordinary Admin API. Do not copy raw headers/tokens into issue trackers.

## Important remaining security and functional gates

- [ ] Confirm the custom REST resource is discovered and routes correctly (200/204/400/403) in **both** Keycloak 26.7.4 and 26.8.2. CI compilation is **not** a runtime test.
- [ ] Confirm the stored Admin Event includes operation, actor, correct realm, resource identifier and counts; if Admin Events are not stored, no durable audit is established.
- [ ] Verify that `client-webhook.alerts.recipients.v1` is present only on the selected realm, no user from `master` is read, and a different realm cannot read or overwrite.
- [ ] Verify no credential disclosure, no client role revoked/granted, no extra webhook sent, no Oracle schema change, and no login/MFA/APEX/OIDC regression.
- [ ] Confirm real SMTP and administrative dashboard tabs remain **unimplemented**; the API only stores recipient settings.
- [ ] Retain the existing UI until a future compatible custom Admin Console extension is built and tested; the declarative `UiPageProvider` alone does not support the required arbitrary dashboard tab.

**Stop/rollback:** uninstall the new JAR and reinstall the previously known good JAR + original config, using standard Keycloak `build` and restart procedure. Stored realm attributes are left in place and inert; no automatic sending or schema rollback. Do not delete Outbox pending rows.
