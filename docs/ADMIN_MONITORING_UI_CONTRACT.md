# Clients Webhook — realm-scoped administrative UI contract (design; not deployed)

Status: **BACKEND FOUNDATION ONLY / UI NOT IMPLEMENTED / EMAIL NOT SENT**.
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
- [ ] Privileged edit API with server-side Keycloak realm authorization and audited configuration changes.
- [ ] Actual two-tab menu working in Keycloak 26.7.4 and 26.8.2; existing per-client UI regression PASS.
- [ ] Per-realm monitor counts/history, read-only pagination and permission filters.
- [ ] Configured SMTP sends real test alert to multiple destinations, no CPF/JWT, with duplicate suppression and retry policy.
- [ ] Integration, backup/restore, disabled-feature and removal regressions; operator approval.
- [ ] Keep feature PR draft and `main` unchanged until release approval.
