# Persistent Webhook Outbox — implementation contract (draft)

Status: **EXPERIMENTAL / NOT DEPLOYED TO PRODUCTION**. HTTP 404 retry implementation is added on the feature branch but requires a manual additive Oracle migration and end-to-end homologation before deployment. Target: Oracle 19c (schema `KEYCLOAK`), Keycloak 26.7.4 and 26.8.2. This document does not activate the Outbox.

## Non-negotiable boundaries

- The provider is optional. Removing its JAR and removing its SPI configuration must leave native Keycloak authentication, authorization, administration, MFA, OIDC and backchannel logout operational after the documented rebuild/restart.
- Do not patch native Keycloak classes, tables, Liquibase changelogs or authentication flows. Use only supported/available extension points and the provider-owned table `KEYCLOAK.KCW_WEBHOOK_OUTBOX`.
- Deliveries run **outside** the administrative transaction. Events are persisted in the same database transaction as the monitored operation; on rollback, the Outbox insert must roll back too.
- The table is already created in homologation. Do not apply DDL automatically from the JAR.
- Activation is explicit and **off by default**. Never run the legacy dispatcher and Outbox sender for the same event.
- When uninstalling, pending Outbox events are *not* delivered automatically. Reconcile pending records and warn dependent federated applications before removal.

## Failure-policy decision (must be explicitly accepted before activation)

The provider cannot both **guarantee an Outbox entry for every successful role revocation** and **guarantee that every native role revocation succeeds while the Outbox database write fails**. Choose and test one policy for monitored administrative events:

- **Transactional fail-closed:** a write failure rejects/rolls back the monitored change. Operationally this may block emergency access revocation.
- **Availability-first:** the monitored change succeeds, but delivery can be lost; requires independent reconciliation/compensating controls.

Neither policy should be silently assumed for production. Native LOGIN/MFA events must not fail merely due to an Outbox write error.

## Outbox processing invariants

1. Each event has one stable `EVENT_ID` (also JWT `jti`) and original `occurred_at`.
2. Persist only minimal signed-event inputs. Do not store a previously signed JWT; generate a fresh RS256 signature at send time, with new `iat`, `nbf`, and `exp` (five-minute validity).
3. An atomic claim is committed before HTTP. A lease allows recovery after a node dies. Completion uses compare-and-set ownership; a competing worker must not overwrite it.
4. Delivery is **at-least-once**, not exactly-once. The recipient must deduplicate by event ID and must remain idempotent. A worker can complete the remote HTTP operation after its lease expires; a second worker may then deliver the same `EVENT_ID`. Never interpret a committed claim as exactly-once delivery.
5. Acknowledgement and retry/failure transitions require the **event ID, current owner and exact attempt count**, preventing completion by a previously leased worker after a newer claim. When a final update affects zero rows, log lost ownership rather than claiming the Outbox was delivered.
6. A 120-second lease currently exceeds the 60-second maximum HTTP request timeout, but this does not guarantee the entire signing/transaction/HTTP flow will always complete before lease expiry. Validate under slow Oracle connections, overloaded nodes and process pauses.
9. HTTP 2xx acknowledges delivery; temporary errors (408, 429, 5xx, timeouts) retain their existing backoff; permanent errors have an explicit terminal/review status.
10. A destination/configuration change must have defined semantics for events already queued. The initial design snapshots endpoint and delivery settings, and documents the consequences.
11. Workers use bounded batches, polling and network timeouts. No worker is started when the feature is disabled. No SQL is executed against the Outbox in disabled mode.
12. Outbound destinations need HTTPS in production and egress/DNS restrictions. Never write JWTs or sensitive event payloads to logs.

## Approved bounded HTTP 404 retry policy (experimental; not yet homologated)

- The existing per-client **Tentativas por ciclo** setting permits 1..5, with default 3. A new per-client **Ciclos maximos para HTTP 404** field permits 1..3, with default 3. The fixed 404 retry window is 30 minutes; it is not editable in the Admin Console. The first limit reached (consecutive 404 responses or 30 minutes since the first 404) ends the event in `FAILED`.
- Only **consecutive HTTP 404 responses** count against the 404 threshold. The SQL worker resets both `HTTP_404_STREAK` and `HTTP_404_FIRST_AT` when scheduling a non-404 retry. A response 2xx finishes `DELIVERED`; 401/403 continue to be immediate `FAILED`. The existing policy for 408/429/5xx remains unchanged, including its currently unbounded total retry lifetime; a separate limit for these errors still needs an explicit decision.
- A new Outbox event snapshots `HTTP_404_MAX_CYCLES` on insertion. The new table columns `HTTP_404_STREAK` and `HTTP_404_FIRST_AT` persist the consecutive streak and first-response timestamp across restarts and worker handover. Existing Outbox records default to `HTTP_404_MAX_CYCLES=0` and keep their previous terminal-404 behavior. Do not backfill old records to enable retries.
- After the final allowed 404, mark `FAILED`, `LAST_HTTP_STATUS=404`, `LAST_ERROR=HTTP_404_RETRY_EXHAUSTED`. When a pending 404 reaches the 30-minute deadline, the next worker claim closes it as `FAILED` with `LAST_ERROR=HTTP_404_WINDOW_EXPIRED`, without an extra HTTP call. A capped `NEXT_ATTEMPT_AT` ensures the worker wakes near the deadline; actual execution may lag the polling interval or node outage.
- **Release dependency:** apply `sql/2026-12-09__kcw_webhook_outbox_http404_policy.sql` manually to the same Oracle 19c instance/schema used by Keycloak *before* installing this JAR. Running new SQL against the old 21-column Outbox would fail and may block monitored role operations. The JAR performs **no DDL**.
- No manual update of `FAILED` rows is supported as a replay policy; an audited requeue mechanism is a separate work item.
- This design must pass unit and actual Oracle 19c end-to-end tests, especially 404 undeploy/redeploy, mixed 404/503/404, 401/403, time window expiry, concurrency and claim fencing. CI alone is not sufficient.

## Tests required before merge

- `mvn clean verify` for both Keycloak 26.7.4 and 26.8.2 in GitHub Actions.
- Listener with feature disabled: legacy contract retained and no Outbox read/write.
- Monitored role grant, revoke and user removal: persisted on commit; none after rollback; exactly one Outbox insert per configured receiver.
- Failure to insert: explicit configured failure policy, validated against actual Keycloak transactions and the APEX administrative flow.
- Non-monitored events, login and MFA: unaffected under Outbox outage.
- Worker claiming/concurrency across **two Keycloak nodes** on Oracle 19c, including lease expiry, re-claim of `PROCESSING`, and a stale owner's attempt to finalize after a new owner has claimed the row (must update **zero** rows).
- Slow/paused worker resumes after lease expiry: verify duplicate remote delivery is possible but cannot overwrite the newer claim, and receiver deduplicates the stable event ID.
- Verify both `markDelivered`, `markRetry` and `markFailed` use the current owner + attempt fence; the basic unit test checks only the shared SQL predicate, not Oracle concurrency.
- HTTP 204, 400, 408, 429, 503, timeout and connection failure; restart with pending and in-flight events.
- Preserve eventId on retry; fresh JWT temporal claims; verify recipient signature, issuer and audience.
- Install, disable, rebuild, remove JAR, rebuild and retest native authentication, user creation, role changes, OIDC and MFA.

## Release safeguards

- Test with a dedicated Oracle homologation database; no production credentials or private certificates in GitHub/CI.
- Measure SQL load and maintain retention, monitoring and alerting for `FAILED`/`PENDING` events.
- Only merge into `main` after review, passing tests and explicit approval. JAR installation and production activation are separate decisions.

## Proposed OUTBOX-RETRY.2: bounded backoff for transient failures (decision pending)

**Status: DESIGN PROPOSAL ONLY; NOT APPROVED / NOT IMPLEMENTED.** Following the 2026-12-17 single-node IDP-01.2 PASS, the sender correctly transitioned from HTTP 503/PENDING after receiver commit to HTTP 204/DELIVERED for the same logical event. The current retry policy for HTTP 408, 429, 5xx and transport exceptions remains unlimited in total duration, and backoff can reach 24 hours between attempts.

Proposed policy for review:
- Preserve auto-retry of transient 408/429/5xx and network errors, treating them distinctly from the already approved bounded HTTP 404 path and terminal authorization/configuration errors (400/401/403).
- Keep per-cycle attempts setting (default 3); initial delays remain 15s, 30s, 5m. Cap later delays at **15 minutes** to prevent an event from remaining unnecessarily dormant after receiver recovery. Preserve event ID and fresh JWT generation.
- A **30-minute pending-age warning** should be emitted/monitored operationally, with owner-defined alert routing; this must not be represented as an existing notification capability.
- Candidate **24-hour automatic retry window**, measured from the *first transient failure*, followed by a terminal state with specific reason **only after** an audited requeue/reconciliation capability and alerting are implemented and homologated. No silent loss of pending security revocations is acceptable.
- Require stable event IDs, receiver durable idempotency, no post-commit duplicate effects, and replay handling that respects newer access state. A manual SQL UPDATE on `STATUS`, `ATTEMPT_COUNT`, `LOCK_OWNER` or `NEXT_ATTEMPT_AT` is **not** an accepted operator procedure.
- Test recovery when receiver comes back after multiple cycles, maximum backoff, stop-condition semantics, alerts, and authorized audited requeue. Retain the current working code until the owner approves product policy; do not modify provider classes or Oracle schema during the policy discussion.

