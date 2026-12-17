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

## Approved OUTBOX-RETRY.2: transient-failure resilience — staged implementation

**Owner approval: 2026-12-17. Status: POLICY APPROVED / IMPLEMENTATION PARTIAL / NOT HOMOLOGATED.** The owner approved the following policy after the single-node IDP-01.2 PASS. The policy must **not** be advertised as fully implemented until the persistence, monitoring, audited replay and Oracle homologation gates pass.

### Approved behavior

- HTTP `408`, `429`, `5xx` and transport failures (timeouts/connection errors) remain automatically retryable. Preserve the same durable `EVENT_ID`, with fresh signed JWT temporal claims for each attempt, and the existing ownership/attempt fencing.
- Keep the configurable per-cycle attempt count (default 3). Preserve initial retry delays (15 seconds after attempt 1, 30 seconds after attempt 2, 5 minutes after attempt 3). **Cap subsequent *transient* retry backoff at 15 minutes**. HTTP 404 retains its independent approved 3-cycle / 30-minute policy. HTTP 400/401/403 remain terminal.
- **Alert after 30 minutes since the first transient delivery failure.** Define destination/operator ownership, repeat-notification and suppression semantics before implementing alerts; a log line alone must not be represented as a functioning alerting channel. Persist the first-failure timestamp for reliable restarts.
- **Automatic transient retry window of 24 hours since the first transient delivery failure.** Once the window expires, transition to a specific review/failure state only when a secure, **audited requeue/reconciliation flow and operational alerts are already implemented and homologated**. Do not silently abandon security-related role revocations or retrofit a terminal limit before safe recovery exists.
- Operator-initiated replay requires authorization, durable audit metadata (actor, timestamp, reason, prior status, event ID), atomic ownership checks, and business-side idempotency plus temporal validity. Manually rewriting Outbox `STATUS`, `ATTEMPT_COUNT`, `LOCK_OWNER` or `NEXT_ATTEMPT_AT` is not an acceptable recovery mechanism.
- Multi-node issuer / canonical hostname / load balancer remains deferred separately; validate this policy first under the currently supported **single active Keycloak worker**.

### Microstage RETRY.2A — CI PASS; Oracle homologation still pending

- `ClientWebhookOutboxRetryPolicy.transientDelaySeconds()` caps the existing delay schedule at 900 seconds. `ClientWebhookOutboxWorker.markRetry()` uses it for transient retry reasons and continues using the original `delaySeconds()` for `RETRYABLE_HTTP_404`.
- Unit tests cover initial timing, very long outages, 1/3/5 attempts per cycle, and unchanged 404 backoff. The retry cap introduces **no database schema change**.
- **GitHub Actions PASS**, run `50059532754` for commit `ffaf20127c147f9f26a1208469635c5e2b1a208a`: both `Keycloak 26.7.4 / Java 21` and `Keycloak 26.8.2 / Java 21` jobs finished successfully. This validates compilation/unit checks only; no Oracle runtime homologation or server deployment has been performed.
- **Only future computed retry delays are capped.** `PENDING` events with an already persisted `NEXT_ATTEMPT_AT` beyond 15 minutes are not automatically advanced by RETRY.2A; changing old rows would require an explicitly designed, audited data operation.
- RETRY.2A does not implement the 30-minute alert or 24-hour stop, and 503 retries remain unbounded in *total duration* until later stages are finished. Do not mark all of RETRY.2 as PASS.

### Microstage RETRY.2B — code and additive migration prepared; Oracle execution pending

- New nullable Oracle column: `TRANSIENT_FIRST_AT TIMESTAMP(6) WITH TIME ZONE` in the **provider-owned** `KEYCLOAK.KCW_WEBHOOK_OUTBOX`. The manual additive script is `sql/2026-12-17__kcw_webhook_outbox_transient_first_at.sql`. DDL must be reviewed/applied by the DBA **before** deploying this revised JAR; the Keycloak provider never auto-migrates tables.
- The first *transient* retry (`RETRYABLE_HTTP_STATUS` for 408/429/5xx or `DELIVERY_EXCEPTION` for transport errors) sets `TRANSIENT_FIRST_AT = COALESCE(TRANSIENT_FIRST_AT, SYSTIMESTAMP)` **inside the current-owner/current-attempt fenced SQL UPDATE**, atomically with `PENDING`.
- The field remains unchanged on later 503/timeout retries, intermixed HTTP 404, successful 2xx/DELIVERED or terminal FAILED events. It retains the earliest first-transient-failure timestamp as historical audit context; no subsequent retry restarts the proposed 24-hour clock. New events start NULL; pre-existing rows are **not backfilled** and receive their first timestamp only upon a new transient failure after migration.
- A 404 before any transient failure does not populate the field. The existing HTTP 404 first-at/streak and its separate 30-minute policy are unaffected.
- **This stage records a timestamp only.** It does not stop retries at 24 hours, send a 30-minute alert, offer audited requeue, or change worker claim/lease/fencing semantics. Alerts must filter nonterminal events explicitly; a completed event can retain its timestamp.
- Test with a new homologation event (after manual schema application) and a controlled HTTP 503: check `PENDING`, nonnull timestamp and HTTP 503; next retry keeps the exact timestamp; receiver restart/204 yields DELIVERED while retaining historical timestamp. Also test mixed 503->404->503 and Keycloak restart. Use read-only Oracle queries, no manual edits to event state.
- CI verifies Java compile/unit behavior but **does not** prove Oracle SQL runtime or transaction atomicity. Do not install updated JAR against the pre-migration schema.

### Microstage RETRY.2C.1A — autonomous overdue detection (LOG SIGNAL ONLY)

**Status: CODE ON FEATURE BRANCH, CI/ORACLE HOMOLOGATION REQUIRED. Not a delivered operational notification.** Following the owner's approval to continue, this increment adds a dedicated monitor thread **only when Outbox is enabled**. No Oracle schema migration, access-role change, new outbound destination or retry-state modification is introduced.

- Independent `ClientWebhookOutboxOverdueMonitor` begins after a 30-second startup delay and scans every **5 minutes**. It opens a short-lived Keycloak DB transaction and issues a read-only aggregate query through the Outbox store; it does **not** claim events, send webhooks, change row status or read payloads, CPF, user IDs or JWTs.
- Only `STATUS IN ('PENDING','PROCESSING')` with `TRANSIENT_FIRST_AT` at least 30 minutes old count as overdue. The query separately counts events beyond 24 hours (informational escalation), using Oracle `SYSTIMESTAMP` rather than JVM clock to decide threshold eligibility. `DELIVERED` and `FAILED` do not count.
- When at least one event is overdue, the monitor emits a stable structured `WARN` message with marker `OUTBOX_OVERDUE_TRANSIENT_30M`, `detection_only=true`, `overdue30m`, `overdue24h`, and `operator_notification=NOT_CONFIGURED`. It logs on first observation, then no more often than every 30 minutes while still overdue, unless the 24-hour count increases. It emits `OUTBOX_OVERDUE_CLEARED` on transition back to zero. After restarting Keycloak with a backlog it will emit another warning on the next scan; this is intentional at-least-once detection, **not** persisted notification deduplication.
- Monitoring errors are logged using safe exception type/JDBC code/SQL state, without disclosing user data or payloads. The monitor has its own scheduler: failure or slowdown in its query must not be allowed to stop delivery polling.
- **Outstanding RETRY.2C.1B (release blocker):** the infrastructure team must define and configure a real monitoring/notification channel (for example its centralized log alert or an approved mail/ticket integration), route this stable WARN marker to on-call support, test alert receipt, recovery/cleared behavior, duplicate suppression, escalation and restart. Without that evidence, **do not call RETRY.2C.1 operational alerts PASS**. The log message is *not* itself a confirmed alert.
- **Outstanding RETRY.2C.2/2C.3:** secure audited requeue/reconciliation, followed by enforced 24h retry cutoff. Recording `overdue24h` alone does not stop retries.

### Remaining gates

- RETRY.2B: apply/review the additive Oracle 19c migration in homologation, demonstrate first timestamp persistence, non-overwrite, 404 continuity, 204 delivery, and restart behavior; never touch native Keycloak tables.
- RETRY.2C: test the new read-only overdue monitor on Oracle 19c, configure and verify an actual operator notification channel; implement safe audited replay/reconciliation, then the approved 24-hour stop. Define status/reason naming and avoid creating irreversible failures.
- RETRY.2D: unit and Oracle 19c integration tests covering 408/429/503, network outage, late recovery, long backoff, expiry, repeated event acknowledgement, permission checks, and restart. Preserve the existing HTTP 404, OIDC and MFA behavior.
- Keep PR #2 draft, `main` untouched and production activation blocked until the required release gates pass.
