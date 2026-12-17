# Clients Webhook — realm-scoped administrative UI contract (design; not deployed)

Status: **VALIDATION/PERSISTENCE + PROTECTED SETTINGS REST CODE / UI NOT IMPLEMENTED / EMAIL NOT SENT**.
Target: Keycloak 26.7.4 and 26.8.2, initially one active Outbox worker.
The existing Clients Webhook list and per-client editor **must not regress**.

## Approved navigation

Keep a **single left-side menu** named `Clients Webhook`. Within it, design two tabs:
1. **Webhooks** — unchanged existing per-client list, create/edit/delete, enabled flags, event/role/URL/timeout/cycle options.
2. **Monitoramento e Administração** — backlog counts, per-event read-only history, 30-minute alerts, permanent FAILED review, notification recipients, and eventual **audited** administrative recovery.

The current `UiPageProvider` is a declarative list/editor. It does **not automatically provide an independent arbitrary React dashboard tab**. `UiTabProvider` has a distinct path/form contract; do not assume that registering a second provider places it inside our custom page. Implement/verify an explicit compatible admin-UI integration for **both** supported Keycloak versions before changing navigation or theme. Do not patch Keycloak's internal Java classes or modify native database schema. If dual-tab integration proves incompatible, preserve the existing menu and defer visual navigation rather than breaking Webhook registration.

## Configuration storage foundation implemented in this microstage

`ClientWebhookAlertRecipients` and `ClientWebhookRealmAlertConfigRepository` implement server-side validation/serialization and a realm-scoped persistence adapter using standard `RealmModel` attributes:

- Key `client-webhook.alerts.recipients.v1` lives on the **explicitly selected RealmModel**. There is **no automatic lookup** of the master realm, its users, role memberships or email addresses. Any email address (including one owned by a master administrator) must be explicitly entered by the authorized administrator **for the current realm**.
- Store **0–10 distinct email addresses**. Normalize case (lower-case) and surrounding whitespace, reject malformed addresses, excessive list length, embedded CR/LF, and header injection. Preserve insertion order and reject corrupted stored values instead of silently dropping recipients. Empty collection removes the attribute.
- The storage format is newline-separated because the validation disallows CR/LF within an address. This is an implementation detail, not a public API.
- No new Oracle Outbox table/DDL is necessary. No existing per-client `ComponentModel` is touched. This data may be visible to administrators able to view realm configuration; classify recipient addresses appropriately.
- `saveRecipients(realm, addresses)` is a **server-side helper only**. It is NOT a public endpoint or a new UI action. Future editing endpoints MUST enforce per-realm admin authorization, CSRF/security requirements of Keycloak admin facilities, audit change actor/time/old/new recipient count, and avoid logging the addresses themselves. Do not expose an unprotected realm REST route.

## ADMIN-UI.2A — protected realm configuration REST adapter (feature-branch code)

**Code prepared; Admin Console tabs remain UNIMPLEMENTED; deploy only in isolated homologation after CI and security review.** Keycloak's existing `UiPageProvider` is kept unchanged because `UiTabProvider` targets existing Admin Console routes, and there is no proven supported path to create an independent dashboard tab inside our custom declarative page on both 26.7.4 and 26.8.2. Introducing an experimental nested route into the existing Clients Webhook page now would risk client registration and would be misleading.

- A standard Keycloak `AdminRealmResourceProviderFactory` registers the protected endpoint prefix `/admin/realms/{realm}/client-webhook-admin` in the selected realm's admin API.
- `GET /recipients` requires `auth.realm().requireViewRealm()` and responds `{"recipients":["..."]}`; `PUT /recipients` requires `auth.realm().requireManageRealm()` and accepts a JSON object with `recipients` array. Missing/malformed input is rejected without applying any change. Both responses require no-store cache headers.
- The API uses Keycloak's admin authentication/authorization context and the resolved `RealmModel` from the admin route; it **does not accept a client-supplied realm ID** and never reads the `master` realm's users or their emails.
- Recipient changes write to the realm attribute helper through the normal Keycloak request transaction and call `AdminEventBuilder` using a dedicated resource type `CLIENT_WEBHOOK_ALERT_RECIPIENTS` and `UPDATE` operation. Event representation contains only `previousCount` and `updatedCount`, **not the addresses**. Admin event storage must be enabled and the event must be inspected in real homologation; code invocation alone is not proof of durable auditing.
- The endpoint cannot send email, change webhook dispatch or Outbox state, manage any client, or trigger replay. It is the future UI backend only. A user who has only `view-realm` cannot edit. Users with no realm-admin access cannot read recipient addresses.
- This uses the Keycloak **Admin Realm REST extension SPI**, which is not a change to the native Keycloak admin UI. The provider is registered by the service loader; compatibility at runtime must be verified with build/restart, 200/204/400/403 results and a negative wrong-realm admin test.

**Remaining explicit UI choice:** Build and version a supported custom Admin Console React extension/theme capable of rendering two internal tabs while keeping the current `UiPageProvider` flow, then homologate on each Keycloak release. Do not silently replace the Webhooks menu or claim two tabs appear merely because the REST API compiles. The new `UiScriptProvider` proposal is not assumed to be available in our two target versions.

## Administrative screen requirements (future independent implementation)

The second tab should display:
- Aggregated counts for PENDING, PROCESSING, DELIVERED, FAILED and overdue transient (30m/24h), tied to **the selected realm** (not all realms or master); use an authorized, paginated, read-only admin endpoint. The current internal overdue detector is a **cross-realm aggregate WARN only** and is not a per-realm dashboard API.
- Search/filter for events by permitted realm/client, status and time. Never render raw `PAYLOAD_JSON`, signed JWT or CPF. Avoid exposing internal destination credentials.
- Editable recipients with add/remove up to 10, clear indication of **save pending vs saved** state, validation errors and confirmation for recipient removal. No automatic emailing of master administrators.
- Settings for 30-minute delay alerts and immediate FAILED alerts, initially **disabled** until actual email transport, durable deduplication, per-realm ownership, alert audit and delivery tests are implemented.
- Eventual manual replay as **separate audited/authorized flow**, not a direct table update. The button must remain absent/disabled until server-side recovery is implemented and homologated.

## Email delivery design (not yet implemented)

- Use the selected realm's configured SMTP after confirming its operational suitability. Do not rely on the master realm's SMTP or users. If a realm has no valid SMTP or recipients, do not mark an alert delivered and surface a safe configuration warning.
- Send only operational metadata: realm, client, event identifier or counts, status, last HTTP status, age and next planned attempt. Never include JWT, CPF, username or original webhook payload. Mitigate recipient enumeration and arbitrary external destination exfiltration with realm admin permission, audit, optional organization-domain restrictions and controlled address changes.
- Sender must not block role revocation, Keycloak login/MFA or Outbox delivery if email service is unavailable. Build durable alert deduplication/status independently of the main Outbox, support retriable email failures without amplifying outbound mail, respect SMTP quotas and alarm resolution/escalation.
- Keep 24-hour automatic FAILED cutoff disabled until **audited requeue** and notification flow are proven.

## Acceptance gates

- [x] Unit contract for 0–10 validated recipients, deduplication, persistence only in the selected realm, error/clear behavior. Code is on feature branch; CI must pass.
- [ ] Privileged edit REST code implemented with server-side realm authorization and invocation of Keycloak `AdminEventBuilder`. Unit tests and CI / actual REST 200/204/400/403, auditing persistence, backup and cross-realm authorization must PASS before closing this gate.
- [ ] Actual two-tab menu working in Keycloak 26.7.4 and 26.8.2; existing per-client UI regression PASS.
- [ ] Per-realm monitor counts/history, read-only pagination and permission filters.
- [ ] Configured SMTP sends real test alert to multiple destinations, no CPF/JWT, with duplicate suppression and retry policy.
- [ ] Integration, backup/restore, disabled-feature and removal regressions; operator approval.
- [ ] Keep feature PR draft and `main` unchanged until release approval.
