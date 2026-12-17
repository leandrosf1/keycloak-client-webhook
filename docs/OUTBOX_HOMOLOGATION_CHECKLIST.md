# Oracle Outbox — homologation checklist (NOT production instructions)

**Status:** Single-node homologation scenarios succeeded on 2026-11-27 (Keycloak 26.8.2 / Oracle 19c / eSegTrab), including normal delivery, receiver-outage retry, recovery after restarting Keycloak with an event pending, and fail-closed rollback when Outbox INSERT privilege is revoked. **Cross-node failover initially FAILED on 2026-12-03 but PASSED on repeat on 2026-12-09**, after Linux HTTPS endpoint corrections: Windows queued a pending event while the receiver was down, Windows was stopped, and Linux delivered it after receiver recovery. Actual simultaneous claims, expired PROCESSING-lease reclamation, rollback in other administrative paths and uninstall remain unverified. The feature defaults to OFF; do not enable on production. Owner approval is required before merge and again before deployment.

## Prerequisites

- Keycloak 26.7.4 or 26.8.2 in a disposable homologation environment; test both versions separately.
- Oracle Database 19c, `KEYCLOAK.KCW_WEBHOOK_OUTBOX` already created, three indexes present, and table initially empty.
- A dedicated test client with ROLE_REVOKED, ROLE_GRANTED and USER_REMOVED webhook configuration; isolated HTTPS receiver returning configurable HTTP responses.
- A known-good backup/recovery process and a way to test two Keycloak nodes sharing the same Oracle database.
- Do not use real CPF, live user accounts, production secrets or real application endpoints.

## Baseline: Outbox OFF

1. Install the experimental **1.3.0-SNAPSHOT** JAR in homologation, rebuild Keycloak using its standard provider deployment procedure and start without any `outbox-enabled` flag.
2. Confirm the startup log says the Outbox is disabled.
3. Verify login, MFA, OIDC, backchannel logout, APEX user creation, role grants and revocations, and user deletion behave as with the prior provider.
4. Verify the table remains unchanged; no Outbox worker must run.
5. Verify the signed JWT receiver contract has not changed.

## Outbox ON (administrative events only)

Set provider-specific options on the homologation server, verifying they are actually read at runtime:

```properties
spi-events-listener--client-webhook-runtime--outbox-enabled=true
spi-events-listener--client-webhook-runtime--outbox-poll-ms=3000
spi-events-listener--client-webhook-runtime--outbox-batch-size=10
```

Rebuild/restart according to the distribution startup mode; never leave two JAR versions installed.

Execute each scenario and record logs, database evidence, receiver calls and Keycloak outcomes:

| Test | Expected outcome |
| --- | --- |
| Revoke configured client role | Same transaction inserts one PENDING event, later DELIVERED on 204 |
| Grant configured client role | Same contract as revocation |
| Remove user with two subscribed clients | One event per subscribed receiver, consistent rollback on failed change |
| Roll back the role change | No committed Outbox row and no outgoing HTTP |
| Unconfigured client or event | No Outbox insert and no webhook call |
| Return 503, 429, 408 or timeout | Persisted retry with stable event ID and new JWT timestamps |
| Return 400 | FAILED and visible for operator review; no automatic endless retry |
| Restart after PENDING | Unsent event picked up after restart |
| Stop node after HTTP but before state update | Recipient deduplicates redelivery by event ID |
| Run two nodes | One owner at a time; a crashed owner recovers after lease expiration |
| Make Outbox INSERT fail | Explicit fail-closed behavior for monitored admin operation; no partial role change; other events unaffected |
| Login/MFA while Outbox is unavailable | Authentication is not rolled back by Outbox errors; nonadmin events still use legacy sender |
| Disable feature with PENDING events | Worker stops; queued events are preserved and require reconciliation |
| Remove JAR, remove explicit SPI options, rebuild | Native KC operations still work; no webhook notifications |

**Do not assume** transaction rollback or the Oracle SQL dialect is correct based only on unit tests. Observe real database state after both the success and rollback paths. Verify that changing an endpoint does not redirect events already queued (destination is snapshotted).

## Homologation evidence — 2026-11-27

**Observed by the environment operator (not reproduced in GitHub CI):**

- Keycloak 26.8.2 started with Outbox ENABLED and without the earlier recurring SQL poll exception, after the Outbox table was provisioned in the database/service used by the Keycloak connection.
- An intentional test `ROLE_REVOKED` for the eSegTrab client was persisted and dispatched to the configured receiver.
- The operator confirmed that the receiving application recorded the event and ended the local access.
- Oracle Outbox row showed `STATUS=DELIVERED`, `ATTEMPT_COUNT=1`, `LAST_HTTP_STATUS=204`, and cleared `LOCK_OWNER` / `LOCK_UNTIL`. Created 09:33:28 and delivered 09:33:31 (local timezone).
- No user IDs, usernames, internal endpoint URLs, raw JWTs or event IDs have been copied into this public repository.

### Receiver outage and recovery — operator-reported, 2026-11-27

- The operator stopped the eSegTrab service to make the configured webhook endpoint unavailable.
- A test client role was revoked in Keycloak while the receiver was unavailable. The role revocation committed and an Outbox record was persisted.
- The operator observed `DELIVERY_EXCEPTION` as the failure reason during delivery attempts and reported **six attempts across two retry cycles** while the service remained unavailable.
- After restarting eSegTrab, the previously queued event was delivered: the receiving system ended access, recorded the event, and the Outbox record transitioned to `DELIVERED`.
- No restart of Keycloak was reported as part of this test. The final HTTP status and final ATTEMPT_COUNT were not separately supplied for this outage scenario.
- In the current Java implementation, `DELIVERY_EXCEPTION` is a `LAST_ERROR` reason; the retryable row's `STATUS` is `PENDING`, then becomes `DELIVERED` on success. This distinction should be verified in the database during future tests.

**Scope:** This demonstrates successful persistent retries and eventual recovery after the *receiver* was offline, as observed in homologation. The separate Keycloak restart test below covers process restart, but **neither scenario** establishes transaction rollback, multi-node exclusivity or production readiness.

### Keycloak restart with pending event — operator-reported, 2026-11-27

- The operator stopped the eSegTrab service and revoked a test role in Keycloak.
- The row was persisted in the Oracle Outbox and remained `PENDING` because the receiver was unavailable.
- The Keycloak server was stopped, left offline for a period, and then started again with the Outbox enabled.
- After restarting, the worker attempted delivery; the record remained pending with `LAST_ERROR=DELIVERY_EXCEPTION` while the receiver was still unavailable.
- The operator restarted eSegTrab. Once `NEXT_ATTEMPT_AT` was reached, the pending event was delivered; the receiving system ended the user's local access and recorded the event, and the Outbox changed to `DELIVERED`.
- This confirms recovery after a full Keycloak restart in this single-node homologation scenario. The event ID was not explicitly compared before and after the restart, so cross-restart ID continuity is inferred from the row progression and should be explicitly verified in another test.
- No production data, user identifiers, event identifiers, endpoint URLs or JWTs are included in this public log.

### Outbox INSERT permission failure and role rollback — operator-reported, 2026-11-27

- The operator temporarily revoked the `INSERT` privilege on `KEYCLOAK.KCW_WEBHOOK_OUTBOX` from the Keycloak JDBC user in a controlled homologation test.
- A monitored client role revocation was attempted through the Keycloak administration interface while the Outbox was enabled.
- The operation failed in the UI, and the server showed `OutboxPersistenceException: Transactional Outbox insert failed` with underlying Oracle `ORA-01031: insufficient privileges` on the Outbox `INSERT`.
- The operator checked that the role **remained assigned** to the user and that **no Outbox record was inserted** for this attempt.
- This is positive evidence of **fail-closed transactional rollback for the tested direct admin-role revocation flow**. It is not evidence that *every* native Keycloak operation or every client integration path has identical rollback behavior.
- **Permission restoration confirmed (operator report, 2026-11-27):** after restoring `GRANT INSERT` for the Keycloak database user, the operator confirmed that normal operation resumed. A separate post-restoration Outbox row showing `DELIVERED` was not supplied; do not claim a fresh end-to-end delivery was independently evidenced.
- No raw SQL bind values, user identity data or internal infrastructure URLs are included here.

**Risk acknowledged:** This safety policy can block urgent role revocations if Outbox INSERT is unavailable. An operational response/override and reconciliation policy must be agreed before production.

**Release note:** No evidence yet for cross-node concurrency, expired leases, duplicate suppression under races, rollback of other paths, or safe uninstall. Do not merge or activate in production solely on these successful tests.

- [x] Receiver outage (service stopped) → repeated delivery failures with persisted retry cycles → receiver restarted → `DELIVERED` and access ended (operator-observed, 2026-11-27).
- [x] Restart Keycloak with an outstanding `PENDING` event; operator confirmed the queued event eventually delivered after restarting both Keycloak and the receiver (2026-11-27).
- [x] Fail-closed rollback of a monitored role revocation when Outbox INSERT is denied (Oracle ORA-01031, role retained, no Outbox entry; operator-observed, 2026-11-27).
- [x] Restore Outbox INSERT privilege; operator confirmed normal operation resumed (2026-11-27).
- [ ] Capture a new `ROLE_REVOKED` Outbox row reaching `DELIVERED` after permission restoration (if not already verified).
- [ ] Test multi-node race/lease recovery, duplicate delivery, other administrative rollback paths, and safe uninstall.

### Updated worker build: post-change regression — operator-reported, 2026-11-27

- The operator installed the new experimental JAR built from commit `b19155f` (Keycloak 26.8.2), which includes the `LOCK_OWNER` + `ATTEMPT_COUNT` fencing improvements.
- A **single role revocation test succeeded** after installing that updated JAR.
- This is a positive single-node regression check only. The operator did **not** provide a new Outbox row, attempt count, HTTP status, or end-to-end receiver evidence for this specific post-upgrade test. Do not mark those as separately verified.
- **Concurrent processing with two active workers remains untested.** The new code should not be treated as cluster-validated based on this regression check.

## Concurrent-worker lease verification — not yet executed

The 2026-11-27 source review introduced additional `ATTEMPT_COUNT` fencing for `DELIVERED`, `PENDING` and `FAILED` completion, in addition to `LOCK_OWNER`. **GitHub CI tests the shared predicate, but does not demonstrate Oracle transaction isolation or two-node behavior.**

Perform only with test accounts and an isolated receiver:

1. Use two running Keycloak instances connected to the same test Oracle schema, with `outbox-enabled=true` on both. Verify both started a worker; do not assume a JGroups cluster implies two active Outbox consumers.
2. Configure a test webhook to return `503`, then revoke one test role. Confirm only one Outbox row is created for this single subscriber, with a stable `EVENT_ID`.
3. When both workers attempt to acquire due events, verify each attempt increments `ATTEMPT_COUNT` only once and that the receiver never sees **concurrent independent side effects** for the same ID (requests can still be repeated sequentially; receiver idempotency is mandatory).
4. To exercise lease expiry, deliberately stop/kill the owning Keycloak process while a test event is `PROCESSING`. Wait until `LOCK_UNTIL` has passed and confirm that a surviving worker reclaims the same row, increases `ATTEMPT_COUNT`, and eventually reaches `DELIVERED` after the receiver recovers.
5. In a controlled fault-injection test, pause the original worker *without* ending its process, allow another worker to reclaim after lease expiry, then resume the original worker. Its old acknowledgement must affect **zero rows**; it must not overwrite the new owner's row state. The receiver may receive a duplicate HTTP call and must deduplicate by event ID.
6. Verify the final row has `STATUS=DELIVERED`, `LOCK_OWNER=NULL`, `LOCK_UNTIL=NULL`, and exactly one local business effect at the receiver.
7. Do not modify `LOCK_OWNER`, `LOCK_UNTIL`, `ATTEMPT_COUNT` or other state manually in a shared environment. Record a test-specific fault-injection method before starting lease-expiry testing.

Watch for the new warning `ownership changed` and compare it with the receiver's idempotency record. A remotely acknowledged event whose database completion was rejected is **not** proof of data loss; the next worker may redeliver the same event.

### Two-node topology, one successful delivery — operator-reported, 2026-11-27

- Windows and Linux Keycloak 26.8.2 instances were simultaneously running against the same Oracle database and deployed with the same provider version and configuration.
- With both nodes online, the operator revoked a test role; the receiver ended the affected test profile.
- The Oracle Outbox row for the event showed `EVENT_TYPE=ROLE_REVOKED`, `STATUS=DELIVERED`, `ATTEMPT_COUNT=1`, `RETRY_CYCLE=0`, `LAST_HTTP_STATUS=204`, and cleared `LOCK_OWNER` and `LOCK_UNTIL`.
- The event was created at 14:00:50 and marked delivered at 14:00:53 (local time, 2026-11-27).
- Operator attributed this successful processing to the Windows node. No Linux-side claim/delivery for this specific event has been shown.
- This confirms normal delivery *with two nodes present*, but it **does not demonstrate an actual simultaneous claim race**, failover to the Linux worker, stale-worker acknowledgement rejection or receiver idempotency under duplicate calls.

### Cross-node failover test failed — operator-reported, 2026-12-03

- Environment: Windows and Linux Keycloak 26.8.2, same provider/build/configuration and Oracle database according to the operator.
- Test setup: eSegTrab receiver stopped; a monitored role was revoked while both nodes were active; Outbox event remained `PENDING`. Windows Keycloak was stopped and the receiver was restarted.
- **Observed:** Linux Keycloak did not deliver the event while Windows was stopped. The Outbox row remained `PENDING`. Once Windows Keycloak was restarted, delivery occurred and the eSegTrab profile was closed.
- **Additional Linux-only test (operator report, 2026-12-03):** With Windows Keycloak stopped, eSegTrab available, and test profile/role restored, the operator revoked the role directly through Linux Keycloak. **No new record appeared in the Outbox**. The operator has not yet explicitly confirmed whether the role revocation committed in this second test or what the Linux startup/runtime logs showed.
- This narrows the investigation toward the *event capture / enqueue path on Linux*, not only worker polling or HTTP reachability. In current source, a monitored role event is ignored when configuration matching fails, Outbox is disabled, or the configured HTTP URL is rejected; the latter logs `Outbox destination rejected` and currently skips insertion (a fail-open gap).
- First checks: Linux logs for `Client Webhook inicializado`, `Client Webhook Outbox ENABLED`, HTTP policy status, `Outbox destination rejected`, and `Erro ao processar ProviderEvent`; effective SPI config; confirm role actually removed; compare same realm/client/role webhook subscription. Do not attribute this to `hostname-strict` without evidence.
- **Result:** FAIL for cross-node recovery. Previous successful deliveries do not establish HA/cluster-ready dispatch.
- **Not yet determined:** whether Linux worker started, whether it queried the correct Oracle service/schema, whether SQL polling/claim failed, whether the row was already due, or whether Linux failed to reach/sign/send to the receiver. No Linux worker log and no before/after `ATTEMPT_COUNT` evidence were supplied.
- **Diagnostic next step:** On a controlled repeat, capture Linux startup `Client Webhook Outbox ENABLED` and its `Outbox polling failed` / `Outbox retry scheduled` / `Outbox delivered` logs; compare `ATTEMPT_COUNT`, `LAST_ERROR`, `NEXT_ATTEMPT_AT`, `SYSTIMESTAMP`, `STATUS`, `LOCK_OWNER`, and `LOCK_UNTIL` while Windows is down, after the event is due. Do not change the JAR or Oracle data until this evidence separates polling failure from sender failure.
- No production activation or PR merge is permitted based on the current HA results.

### Cross-node PENDING recovery PASS — operator-reported, 2026-12-09

- Operator moved the eSegTrab receiver to HTTPS, corrected the configured endpoint URI, and reported a successful Linux-originated webhook delivery. A previous incorrect endpoint yielded `STATUS=FAILED`, `LAST_ERROR=PERMANENT_HTTP_STATUS`, `LAST_HTTP_STATUS=401`; the HTTP 401 was associated with the earlier URI, not Oracle persistence.
- For the takeover test, both Keycloak nodes used the shared Oracle Outbox. The receiver was stopped; a role event was generated from Windows and persisted for retry. Windows Keycloak was then stopped, eSegTrab restored, and Linux successfully completed processing without Windows restarting.
- **Result: PASS for recovery of an event queued by one node and delivered by the other.** Operator explicitly confirmed the Linux completion. The final SQL values (`STATUS`, `ATTEMPT_COUNT`, `LAST_HTTP_STATUS`, stable `EVENT_ID`) and receiver event-count evidence were not independently supplied for this run; retain as follow-up evidence, not assumed facts.
- This supersedes the earlier failover test's outcome for the corrected environment, while preserving the previous failure as diagnostic history.
- **Still untested:** true concurrent claim race, `PROCESSING` owner crash and expired lease recovery, stale completion fencing under race, receiver idempotency under duplicate HTTP and event ordering.

**Next controlled evidence:** Verify final SQL state and receiver logs for the successful cross-node test, then execute an isolated race test with both workers competing for due Outbox entries. Use separate tests for a worker crash while the event remains `PROCESSING` and for stale-worker ownership fencing.

### Multi-node batch delivery: four events, receiver URI mismatch — operator-reported, 2026-12-09

- With the eSegTrab HTTPS receiver stopped, the operator revoked roles for two test accounts via Linux Keycloak and two via Windows Keycloak; all four event records were observed as `PENDING` in the shared Oracle Outbox.
- When the receiver restarted, the two events originating on Linux were handled and the access profiles ended. The two events originating on Windows received HTTP `401` (not 404, as initially reported) because the receiver accepted only the Linux-associated `iss` (`portalacessoauthdev`) while the Windows event carried `svd210`; both were marked `FAILED` with `LAST_ERROR=PERMANENT_HTTP_STATUS`.
- **Clarification:** `ENDPOINT_URL` was correctly configured to target the HTTPS eSegTrab host `svh206clone`; the mismatch was JWT `iss`, not the destination URL. The Linux event issuer was `portalacessoauthdev` and the Windows event issuer was `svd210`. The receiver trusted only `portalacessoauthdev`, which explains HTTP `401`. These are independent Keycloak instances used for testing, without a shared external load-balanced hostname.
- After adjusting eSegTrab to accept the Windows-associated issuer for controlled homologation, the operator **manually changed both FAILED records back to PENDING** and observed eventual completion of the remaining two access terminations. This manual edit is not a supported production replay mechanism.
- **Result:** all four administrative changes ultimately propagated, but the first end-to-end attempt was **not clean** due to receiver configuration mismatch; the reprocessing of HTTP 404 is an **operator-driven recovery test**, *not* evidence of an automatic retry of permanent failures. This test also does **not** prove two workers claimed the same event concurrently, nor which node delivered each event: the node that created a row is not necessarily the delivery worker.
- **Safety:** SQL status editing bypasses application state transition and claim fencing; do not use as a supported replay procedure or production runbook. Provide a reviewed, ownership-safe requeue/reconciliation mechanism before production.
- **Issuer investigation:** `WebhookJwtSigner.issuer()` captures the request's FRONTEND realm issuer into the persisted event snapshot. `ClientWebhookOutboxWorker` reuses that issuer regardless of delivery node. Both Keycloak instances representing the same realm should be configured to publish the intended canonical issuer; do not relax JWT issuer verification to accept arbitrary hosts.
- Further evidence required: all four final row states with HTTP status and cleared locks; both nodes' delivery logs with event IDs (redacted externally); eSegTrab deduplication records; precise receiver rejection origin (proxy/servlet/JWT validation), and actual parallel claim instrumentation.

### eSegTrab WAR undeploy while JBoss remains running — operator-reported, 2026-12-09

- In JBoss EAP 6.4, the operator performed an intentional undeploy of `segtrab.war` while leaving the HTTPS host `svh206clone` running. Accessing the absent application returned HTTP `404`.
- A `ROLE_REVOKED` event initiated from Windows Keycloak was persisted in the shared Oracle Outbox, attempted, and marked `STATUS=FAILED`, `LAST_HTTP_STATUS=404`, `LAST_ERROR=PERMANENT_HTTP_STATUS`.
- **Current code is consistent with the outcome:** `ClientWebhookOutboxHttpSender.isRetryable(status)` recognizes only 408, 429 and >=500. HTTP 404 is therefore permanent in the current implementation, even when due to temporary undeploy.
- **Product gap:** distinguish temporary unavailability of a known webhook route from a permanently wrong URL. Prefer the upstream gateway/availability layer returning HTTP 503 during planned maintenance when feasible, plus consider an explicitly configured, time-/attempt-bounded retry-on-404 policy for known receivers. Preserve 401 as non-retryable for issuer/authentication problems. Do not change all 404 responses to endless retries globally.
- A previously failed event will **not** be picked up automatically by the present worker after redeploy. Define audited, ownership-safe requeue/reconciliation before production; avoid manual SQL changes as an operating procedure.
- **Evidence status:** observed 404 mapping and state transition, **not yet tested:** re-deploy followed by automated successful recovery, because current code deliberately does not retry 404.

### OUTBOX-RETRY.1: approved bounded HTTP 404 retry — pending homologation

- Change approved by owner on 2026-12-09: 1..5 attempts per cycle (default 3); 1..3 maximum consecutive HTTP 404 cycles (default 3); fixed, non-editable 30-minute cap from the first 404.
- Feature-branch code and additive SQL migration prepared; **do not deploy the new JAR until the Oracle schema migration has been reviewed and applied in homologation**. Migration is `sql/2026-12-09__kcw_webhook_outbox_http404_policy.sql`.
- New rows capture their configured maximum 404 cycles. Legacy rows have `HTTP_404_MAX_CYCLES=0` and retain immediate 404 FAILED behavior.
- Before testing, verify all three new columns exist (`HTTP_404_MAX_CYCLES`, `HTTP_404_STREAK`, `HTTP_404_FIRST_AT`), that both Keycloak nodes share the migrated database and that both receivers accept the intended issuers.
- [ ] Run unit checks on KC 26.7.4 and 26.8.2 and capture Actions results.
- [x] 404 from temporary JBoss WAR undeploy then redeploy: operator confirmed successful delivery in cycle 3, access closure and `kc_webhook_evento` audit record (2026-12-14). Exact same `EVENT_ID`, fresh JWT temporal claims and final SQL values have not yet been independently supplied.
- [ ] Repeated 404 with 3 attempts x 3 cycles: only 9 HTTP 404 responses, then FAILED with HTTP_404_RETRY_EXHAUSTED, no subsequent send.
- [ ] 5 attempts x 3 cycles reaches the fixed 30-minute cap if earlier than 15th 404; no more outbound POST after expiration.
- [ ] Mixed 404 -> 503 -> 404: 404 streak resets and next 404 begins a fresh window; general 503 retries remain unchanged.
- [ ] 401, 403, 400 remain terminal; 408, 429, 5xx and network errors retain prior backoff; 2xx delivers immediately.
- [ ] Two nodes compete for a 404 retry; exactly one active claim at a time, no missed deadline or duplicate business effect.
- [ ] Existing Outbox rows created before migration retain previous 404 behavior.
- [ ] No alterations to native Keycloak tables; manual migration applied only to provider-owned table.
- [ ] Verify UI rejects HTTP 404 cycle values 0, 4, 1000 and attempts outside 1..5. Missing config uses default.
- [ ] Review new SQL semantics on real Oracle 19c and confirm rollback/ownership fencing.
- [ ] Keep PR draft and production blocked until all gates pass.

### OUTBOX-RETRY.1 undeployed WAR: premature FAILED on fourth HTTP 404 — operator-reported, 2026-12-10

- Operator screenshot showed per-client `Tentativas por ciclo=3`, `Ciclos maximos para HTTP 404=3`, timeout 3000ms and monitored `ROLE_REVOKED`.
- Oracle result for one test event (identifiers omitted): `STATUS=FAILED`, `ATTEMPT_COUNT=4`, `RETRY_CYCLE=1`, `LAST_HTTP_STATUS=404`, `LAST_ERROR=PERMANENT_HTTP_STATUS`, `HTTP_404_MAX_CYCLES=3`, `HTTP_404_STREAK=3`. Event created ~09:32:14; last update ~09:38:01, both local 2026-12-10.
- **Result FAIL:** under the approved default policy, 404 responses 1–8 should remain pending and the ninth consecutive 404 should end in `HTTP_404_RETRY_EXHAUSTED`, unless the 30-minute cap expires first. Only ~5m47s elapsed, thus the cap did not apply.
- **High-priority suspected mixed runtimes:** Current feature branch `ClientWebhookOutboxWorker` handles 404 separately and cannot generate `PERMANENT_HTTP_STATUS` for HTTP 404 with `HTTP_404_MAX_CYCLES=3`. Three updated-worker retries can set `HTTP_404_STREAK=3`; a fourth claim by an older worker (from another node or a stale optimized build) can set generic `PERMANENT_HTTP_STATUS` without changing the streak. This fits the observed row, but node-by-node logs/JAR hashes are required to confirm.
- **Next evidence:** correlate the event ID and ~09:38 timestamp in both Windows/Linux worker logs; compare actual deployed JAR SHA-256 and verify optimized Keycloak rebuild/runtime on each node. Do not manually flip `FAILED` to `PENDING` or alter other Outbox columns.
- Retest only after ensuring both running workers load the same reviewed compatible build. Preserve the old row as evidence. Keep PR draft; do not deploy to production.

### HTTP 404 exhaustion PASS — operator-reported, 2026-12-14

- Both Windows and Linux Keycloak nodes were active against the shared Oracle Outbox, while the JBoss eSegTrab WAR remained **undeployed** and its HTTP(S) endpoint returned `404`.
- A test client role was revoked via Windows Keycloak. The operator observed **nine HTTP 404 delivery attempts in three cycles** with the approved per-client limits of three attempts per cycle and three maximum 404 cycles.
- Final Outbox state reported by the operator: `STATUS=FAILED`, `LAST_HTTP_STATUS=404`, `LAST_ERROR=HTTP_404_RETRY_EXHAUSTED`.
- **Result: PASS for consecutive HTTP 404 attempt/cycle exhaustion and terminal classification in this two-node-enabled environment.** This supersedes the *outcome* of the 2026-12-10 premature fourth-attempt failure for the new test but does not establish why the previous test failed. Its suspected mixed-version cause still requires runtime/hash evidence.
- The operator did not independently supply the final row values for `ATTEMPT_COUNT`, `RETRY_CYCLE`, `HTTP_404_STREAK`, `LOCK_OWNER`, and `LOCK_UNTIL`, or per-node ownership logs; nine-attempt/three-cycle counts are operator-reported.
- This does **not** prove both workers contested the *same* claim, nor validate the fixed 30-minute deadline, receiver recovery mid-retry, or the receiver's duplicate-event idempotency.
- **Next isolated test:** After a fresh role event is queued with eSegTrab undeployed, redeploy the WAR **before** the configured ninth consecutive 404 and the 30-minute deadline. Confirm the same event reaches `DELIVERED` with HTTP 204 and cleared claim locks, without editing the Outbox SQL state.

### HTTP 404 recovery after redeploy PASS — operator-reported, 2026-12-14

- Operator repeated the temporary eSegTrab WAR undeploy scenario, preserving the shared Oracle Outbox and its configured per-webhook `3 attempts/cycle x 3 cycles` HTTP 404 retry policy.
- The first two retry cycles completed while the WAR was undeployed. The operator redeployed eSegTrab **after cycle 2** and, during cycle 3, the pending webhook was successfully sent and processed.
- The operator confirmed that the affected user's eSegTrab access was closed and that the receiving application persisted a control record in `kc_webhook_evento`.
- **Result: PASS for functional recovery after temporary HTTP 404 and receiver redeploy, without reported manual SQL requeue.** This complements the separate 9-attempt exhaustion test.
- Not independently supplied for this event: final Outbox `STATUS=DELIVERED`, `LAST_HTTP_STATUS=204`, unchanged `EVENT_ID`, precise `ATTEMPT_COUNT`/`RETRY_CYCLE`, cleared `LOCK_OWNER`/`LOCK_UNTIL`, and receiver-side deduplication count. Request a read-only SQL snapshot if formal closure requires these exact field-level assertions.
- Remaining gates: simultaneous two-worker claim race, lease takeover from `PROCESSING`, stale-owner fencing, 30-minute deadline and production-safe requeue controls. PR remains draft; no production approval inferred.

### MULTI-NO.2A Windows-to-Windows PROCESSING lease takeover — partial PASS, 2026-12-15

- Environment: two Keycloak 26.8.2 Windows nodes sharing the Oracle 19c Outbox. Windows 1 initially active and Windows 2 initially stopped. The eSegTrab receiver was configured with a controlled **45-second delay**, and the Webhook timeout was 60,000ms.
- Test event (identifier masked here; full ID available in operator-only SQL evidence) was created on 2026-12-15 at 15:14:07 local. Windows 1 claimed it as `PROCESSING` with a non-null owner beginning `f67a8812` and `LOCK_UNTIL=15:16:10.498 -03:00`. The operator stopped Windows 1. Oracle retained the claim during the outage.
- Windows 2 was started; the operator observed a new owner beginning `f48cbb00` with `LOCK_UNTIL=15:24:47.942 -03:00`. The changed owner and later lease are **direct evidence of PROCESSING lease takeover across two worker instances** (the precise claim timestamp and log traces remain to be captured).
- The receiver completed the access revocation after the delay. Nevertheless, subsequent Windows 2 outbound attempts received HTTP `503` and were scheduled as retryable: final observed Outbox `STATUS=PENDING`, `ATTEMPT_COUNT=12`, `RETRY_CYCLE=4`, `LAST_HTTP_STATUS=503`, `LAST_ERROR=RETRYABLE_HTTP_STATUS`, `UPDATED_AT=15:54:55.591 -03:00`, `NEXT_ATTEMPT_AT=16:34:55.591 -03:00`; no current owner/lease. The 40-minute delay after attempt 12 agrees with the existing uncapped 503 backoff.
- **Result: PARTIAL PASS** for surviving-node acquisition after interruption of a PROCESSING owner; **not a PASS** for end-to-end delivery acknowledgement or stale owner fencing. The state is correct for a 503 response, but the sender has not received a final HTTP 2xx even though the user was revoked in eSegTrab.
- **Open investigation (do not assert root cause):** correlate exactly one event ID across both Keycloak logs, JBoss servlet logs and gateway/proxy logs; determine who generated 503, elapsed time to 503 versus the 45-second servlet delay, whether `kc_webhook_evento` stores the event and returns HTTP 204 for duplicate requests. An intermediary response timeout shorter than 45 seconds or receiver duplicate-response handling are hypotheses only.
- **Operational warning:** current HTTP 503 backoff has no global retry-count or wall-clock cap. Do not delete or mutate Outbox SQL rows to stop the retry. During homologation, safely stop the remaining worker if retries should be paused; preserve the event and log evidence. Disable the artificial servlet delay before re-testing acknowledgement.
- Follow-up test: with deduplication and endpoint response fixed, resume the healthy receiver/worker, verify the same `EVENT_ID` transitions to `DELIVERED` with 2xx and cleared owner/lease, and confirm exactly one business effect. Independently test a paused stale owner resuming after takeover and verify its fencing update affects zero rows.
- Do not merge PR #2 or activate production on the basis of this partial pass.

### MULTI-NO.2A: receiver event-ID and closure confirmed — operator-reported, 2026-12-15

- The eSegTrab table `kc_webhook_evento` contains the same event UUID as the test Outbox row from the 2026-12-15 Windows 1 -> Windows 2 `PROCESSING` lease recovery scenario. The row shows `ROLE_REVOKED`, the monitored client role, and `STATUS=ENCERRADO`. Personal identifiers are intentionally omitted from this documentation.
- Receiver `occurred_at=2026-12-15T18:14:07.508240300Z` corresponds to local ~15:14:07 (-03:00), matching the Outbox event creation time. Receiver closed the access at **15:14:56.250 (-03:00)**, ~49 seconds after event occurrence, consistent with the 45-second servlet test delay.
- This **confirms the receiver processed the same logical event and completed the intended access revocation**, independently of whether the originating/outstanding sender attempt received its HTTP acknowledgement.
- The Keycloak Outbox was last observed `PENDING`, `ATTEMPT_COUNT=12`, `RETRY_CYCLE=4`, `LAST_HTTP_STATUS=503`, `LAST_ERROR=RETRYABLE_HTTP_STATUS`. Consequently, durable delivery acknowledgement remains **unconfirmed**. Do not call the whole end-to-end scenario PASS.
- No evidence yet distinguishes whether the 503 was generated by JBoss/servlet, reverse proxy/WAF, or another intermediary. Compare Keycloak HTTP send timestamps with proxy and JBoss access logs. Request the exact HTTP response returned on a subsequent duplicate `EVENT_ID`: confirmed duplicates should acknowledge successfully (2xx, preferably 204) without repeating the business action, after full JWT and event validation.
- Controlled next step: remove the 45-second delay, preserve the same pending Outbox row, permit Windows 2 to retry, and confirm `DELIVERED`/2xx, cleared `LOCK_OWNER`/`LOCK_UNTIL`, and exactly one business-side access closure. Do not modify the Outbox row manually. If another 503 occurs, capture server/proxy evidence rather than continuing unattended retries.
- Separate gates still open: stale-owner fencing under resumed Windows 1; bounded retry policy for 503/timeouts; 30-minute 404 deadline; concurrent claim collision.

### MULTI-NO.2A deferred: canonical issuer / load balancer dependency — owner decision, 2026-12-15

**Decision: DEFER MULTI-NODE COMPLETION; proceed with single-node homologation.** The owner confirmed that the current operating topology uses only one Keycloak server in practice, while the intended future topology will use a load balancer and a single canonical issuer. Do **not** mark end-to-end multi-node delivery, stale-worker fencing, simultaneous claims, or full high availability as passed.

- Verified so far: Windows 1 claimed an event in `PROCESSING`, was stopped, and Windows 2 subsequently obtained a different `LOCK_OWNER` for the same `EVENT_ID`; takeover of the expired claim was observed (PARTIAL PASS).
- Receiver eSegTrab confirmed the same event as `ENCERRADO`; the Outbox continued with HTTP `503` and `PENDING`, despite retries. HTTP acknowledgement and end-to-end dual-node success were **not** proven. The unresolved 503 origin may involve JWT issuer handling, receiver/proxy responses or duplicate-event handling; do **not** assert a root cause without logs.
- The Outbox snapshots issuer when the administrative event is created and preserves it when another node signs fresh delivery JWTs. A sender switching nodes does **not** change the event's JWT `iss`. For production HA use a properly configured **canonical realm issuer** and stable JWKS/discovery endpoint, rather than relying on per-host issuers or disabling issuer verification.
- **Deferred debt**: full two-node topology, canonical hostname/load balancer, issuer/signing/JWKS consistency, genuine claim collision, expired lease recovery acknowledgement, stale completion fenced (0 rows), receiver idempotency during duplicate delivery, verified absence of duplicate business effects.
- **Current-scope operating restriction**: test and initially operate the feature with **one active Outbox worker / one Keycloak node only**. This is not an approval for production deployment. A second worker must not be introduced until the multi-node gates are completed; owner must approve the future architecture and release.
- **Before additional single-node testing**: restore eSegTrab with no injected sleep/locks, configure the intended issuer, reconcile the pending 503 event read-only, and record whether the receiver returns 204 on an authenticated, previously processed `EVENT_ID`. Do not manually edit Outbox rows. The 503 retry policy is currently unbounded and requires a separate bounded retry/alerting decision before production.
- Prioritize subsequent **single-node** release gates: duplicate `EVENT_ID` acknowledgment/idempotency; explicit HTTP 401/403/408/429/503 and connection-failure behavior; retention/monitoring; transaction rollback/availability policy; disable/uninstall regression. Preserve PR #2 as draft, `main` unchanged, and production blocked until remaining core gates are satisfied.

### IDP-01 single-node baseline PASS — operator-reported, 2026-12-17

- Environment reset to **Windows 1 only**; Windows 2 stopped, receiver eSegTrab enabled without artificial delay, configured to validate the issuer from Windows 1, test user active and no pre-existing pending events reported.
- The operator revoked the test client's role. The Keycloak webhook was delivered and the test user's access was closed. In eSegTrab, `kc_webhook_evento` showed `ENCERRADO`; the Keycloak Oracle Outbox showed `DELIVERED` with HTTP `204`.
- **Result: PASS for single-node normal delivery / clean baseline.** No SQL row snapshot was provided for attempt count, cycle count, lock fields or receiver de-duplication count; do not infer those beyond the operator's statement.
- **IDP-01.2 — PASS (operator-reported, 2026-12-17):** In a controlled single-Windows-1 test, the first webhook POST completed access revocation in eSegTrab and persisted `ENCERRADO`, but a test-only HTTP `503` response after processing left the Keycloak Outbox at `PENDING`, `LAST_HTTP_STATUS=503`. The next automatic attempt for the event was acknowledged with HTTP `204`, and the Outbox moved to `DELIVERED`. This demonstrates sender recovery after an unsuccessful acknowledgement and the receiver's completed-event acknowledgement path in this scenario. Independent evidence of a single business-side closure (e.g. audit count for same JTI), exact attempts/cycles, log correlation, and transaction commit boundary has not been supplied; do not overclaim those properties.
- **Restore after IDP-01.2:** disable/remove the homologation-only HTTP 503 injection, redeploy the normal receiver if necessary, keep only Windows 1 active, and verify no retrying test events remain. Do not edit provider-owned Outbox rows manually.
- **Open scope:** separate concurrency/idempotency gate and the unbounded 503 retry policy; multi-node remains deferred pending the canonical issuer/load balancer architecture.
- A false 503 before commit, or an exception that rolls back the receiver transaction, would not test lost acknowledgment. If the servlet owns no explicit commit, inspect its service/DAO transaction boundary before injection.
- Keep scope single-node until future canonical issuer / load balancer debt is addressed. No production approval or merge implied.

### OUTBOX-RETRY.2C.1 — simulated 30-minute alert eligibility SQL PASS, 2026-12-17

- The operator executed a read-only `WITH CENARIOS` Oracle SQL simulation, **without inserting or modifying Outbox rows**, and supplied a result screenshot. All four cases matched the intended **candidate eligibility** rules:
  - `PENDING_29_MIN` -> `NAO_ALERTAR`
  - `PENDING_31_MIN` -> `ALERTAR`
  - `PROCESSING_31_MIN` -> `ALERTAR`
  - `DELIVERED_40_MIN` -> `NAO_ALERTAR`
- **Result: SQL eligibility logic PASS only.** This does **not** evidence the actual scheduled alert job, delivery channel, deduplication, reliable restart, authorization, recipient, audit logs, escalation or any 30-minute alert in operation. The monitoring implementation is still PENDING.
- Production blocking items still include operational alerting, authorized/audited failed-event recovery/reconciliation, enforced 24h retry window (only after safe recovery exists), and single-node release/regression gates. Multi-node HA remains deferred to canonical issuer/load-balancer stage by owner decision.

### ADMIN-UI.2A — protected REST endpoints (code; Admin Console tabs not yet available)

- [x] `AdminRealmResourceProviderFactory` registered as `client-webhook-admin` without changing the current `Clients Webhook` `UiPageProvider` or theme.
- [x] `GET /admin/realms/{realm}/client-webhook-admin/recipients` requires `view-realm` and returns recipient addresses **only from that realm**.
- [x] `PUT /admin/realms/{realm}/client-webhook-admin/recipients` requires `manage-realm`, validates 0..10 recipients atomically, and calls Keycloak `AdminEventBuilder` with custom resource `CLIENT_WEBHOOK_ALERT_RECIPIENTS` and changed **counts only**. No email addresses/CPF/JWT in the recorded event representation.
- [x] **ADMIN-UI.2A CI PASS**: code commit `4211c2f2a32ced9baae763ca937666b324e5f47f`, GitHub Actions run `50143493924`, both Keycloak 26.7.4 and 26.8.2 on Java 21 passed. Unit tests cover denied read/write, read-only administrator, input validation, authorized write, unrelated realm isolation, and address-free audit counter contract. This is **not** a real Admin REST endpoint or persisted Admin Event validation.
- [ ] **RUN IN HOMOLOGATION**: install the reviewed JAR with a safe backup and on **Windows 1 only**, then verify GET `200`, PUT `204`, invalid `400`, unauthorized/cross-realm `403`, `Cache-Control: no-store`, and the actual persisted admin event (enable admin-event storage if necessary).
- [ ] Confirm that no master administrator lookup occurs and a user with only `view-realm` cannot update recipients. Check GET response/realm attribute after restart, and that an authenticated administrator of an unrelated realm cannot read another realm's recipient list.
- [ ] Verify no native login/MFA/OIDC/role administration regression, no Outbox schema changes and no webhook dispatch caused by updating recipients. The implementation currently never sends email.
- [ ] **Two actual tabs in the existing custom menu remain UNIMPLEMENTED.** `UiTabProvider` is not equivalent to a dashboard tab in a custom declarative page. Keep the requested navigation design and evaluate a compatible custom Admin Console extension/theme separately before shipping.
- [ ] Do not deploy to production, merge PR #2 or enable any notification/replay just because these endpoint unit tests pass.

### ADMIN-ALERTS.1 — per-realm multiple email recipient storage (backend foundation)

**Feature-branch code only; no screen, REST endpoint, SMTP sending or notification activation.** Requirement approved by owner: keep a single `Clients Webhook` menu and eventually two internal tabs (`Webhooks` and `Monitoramento e Administração`); support multiple explicitly configured operational-alert emails **per realm**, no automated master admin lookup.

- [x] Backend model/helper `ClientWebhookAlertRecipients`: 0..10 validated/normalized addresses, deduplicated, rejects CR/LF/header injection and malformed entries; fails closed on corrupt persisted data.
- [x] Keycloak realm-scoped repository `ClientWebhookRealmAlertConfigRepository`: one attribute `client-webhook.alerts.recipients.v1` stored on explicitly passed `RealmModel`; does not inspect `master`, alter client webhook components, Outbox Oracle rows or native authentication.
- [x] Unit checks for duplicate handling, 10-item cap, cross-realm isolation, invalid changes and clearing list. **GitHub Actions CI PASS** on code commit `f597bc12c5a979bd92946c93ae1bc830076fce9b`, run `50115789230`: Keycloak 26.7.4 and 26.8.2, Java 21. This does not validate the future UI, SMTP or live realm persistence.
- [ ] Confirm per-realm attribute persistence on actual Keycloak 26.7.4/26.8.2 runtime and that no recipient configuration leaks across realms.
- [ ] Implement **authorized, audited realm-scoped** administration endpoint and a compatible two-tab Admin Console surface; test current client list/add/edit/breadcrumb regression. Declarative `UiPageProvider` alone is not proof of an arbitrary second tab; UI remains unimplemented.
- [ ] Implement SMTP per realm and reliable alert delivery/deduplication; no email is sent by this micro-lot.
- [ ] Complete permissions, operator ownership, 30-minute/FAILED alert triggers, delivery audit, disabled-mode and uninstall tests.
- See `docs/ADMIN_MONITORING_UI_CONTRACT.md`. PR #2 remains draft; production remains blocked.

### OUTBOX-RETRY.2C.1A — overdue detection monitoring (CODE PREPARED, NO OPERATOR NOTIFICATION YET)

- The operator's prior synthetic Oracle `WITH CENARIOS` confirmed the pure threshold predicate 29m -> no alert, 31m pending/processing -> eligible, 40m delivered -> ineligible. This does **not** prove an automatic monitor or a delivered notification.
- The feature-branch build now includes a **read-only independent monitor**, active only when Outbox is enabled. It checks for `PENDING` / `PROCESSING` with `TRANSIENT_FIRST_AT` >= 30 minutes old every **5 minutes**, beginning approximately **30 seconds after Keycloak startup**.
- A qualifying backlog logs a WARN marker `OUTBOX_OVERDUE_TRANSIENT_30M` with aggregated `overdue30m` and `overdue24h` counts. It repeats every 30m if persistent, or sooner for an increase in 24h count; it logs `OUTBOX_OVERDUE_CLEARED` when the backlog clears. No CPF/JWT/event payload is included. If an Oracle query fails, monitor errors are reported separately without interrupting the delivery scheduler.
- [x] **CI PASS**: GitHub Actions run `50111944299` completed successfully for Keycloak **26.7.4** and **26.8.2** / Java 21 on commit `4f0bc1ae3e343f3554ca2dddc6426d0d09b74cec`. CI verifies compilation/unit tests, **not** an Oracle runtime monitor signal or operator notification.
- [ ] **Outbox OFF regression**: no monitor warnings, no Outbox SQL, normal login/MFA/APEX/OIDC.
- [ ] **Outbox ON normal regression**: no late events -> no warning, normal role revocation -> HTTP 204 / DELIVERED.
- [ ] **Integrated late-event detection**: under a dedicated isolated Oracle homologation fixture, verify one legitimate eligible pending item produces the WARN after the threshold and a delivered row does not. Do not modify genuine prior event timestamps or attempt counters with manual SQL.
- [ ] **Monitor failure isolation**: an injected monitoring DB/query failure logs `OUTBOX_OVERDUE_MONITOR_ERROR` without stopping webhook delivery.
- [ ] **Operator notification (separate RETRY.2C.1B; BLOCKING)**: select the alert channel, configure centralized monitoring/ticket or e-mail route, verify delivery to owner/on-call, suppression, restart and resolution/escalation. **The provider WARN is a detection signal only, not a delivered alert.**
- [ ] **24h cutoff (separate RETRY.2C.3; BLOCKING)**: remains disabled until audited requeue/reconciliation and real operational alerts pass.
- Production stays blocked; PR draft and `main` unchanged.

### OUTBOX-RETRY.2B — first transient failure timestamp / Oracle 19c (PENDING)

**2026-12-17: operator confirms RETRY.2B migration applied, new column validated, and baseline normal HTTP 204 delivery PASS in homologation with Windows 1.** Next: verify first 503 sets `TRANSIENT_FIRST_AT` and a subsequent 204 preserves it. Exact Oracle event row values were not supplied in this report; the remaining functional cases are PENDING. GitHub and the JAR do not apply DDL. Before installing the new JAR, verify the column type, nullability, and exact Oracle service/schema. Do **not** install the new provider JAR without the DBA first applying `sql/2026-12-17__kcw_webhook_outbox_transient_first_at.sql` to the exact homologation Oracle service/schema used by Keycloak. No native Keycloak tables or Liquibase files are changed. Preserve previous SQL migrations.

Preflight with DBA: record database identity, backup/change-window approval and `ALL_TAB_COLUMNS` absence of `TRANSIENT_FIRST_AT` before executing the one-time additive `ALTER TABLE`. Verify its `TIMESTAMP(6) WITH TIME ZONE` type and nullable status afterwards. **Never rerun the DDL blindly.**

After DBA migration and installing the reviewed build on **Windows 1 only**, with the eSegTrab receiver restricted to that issuer and the test-only 503 injection disabled, perform the following read-only assertions on a new event:

- [x] Normal HTTP 204: operator confirmed first test PASS after schema validation; exact row snapshot (including `TRANSIENT_FIRST_AT IS NULL`) not independently provided.
- [x] Controlled first HTTP 503 (authorized receiver test simulation): `PENDING`, HTTP `503`, `TRANSIENT_FIRST_AT=2026-12-17 10:45:03.928 -03:00` — operator confirmed 2026-12-17. `EVENT_ID`, attempt count and full row snapshot not supplied.
- [x] RETRY.2B.3: controlled **three-attempt** sequence (planned 503 → 503 → 204) — operator observed identical `TRANSIENT_FIRST_AT` values at all three snapshots: `2026-12-17 11:43:48.526 -03:00`. This confirms timestamp continuity over repeated attempts. Individual HTTP statuses/attempt counters and event ID were not separately supplied in this message; retain that evidence qualifier.
- [x] Second attempt: `DELIVERED`, HTTP `204`, and `TRANSIENT_FIRST_AT` remained **exactly** `2026-12-17 10:45:03.928 -03:00` — operator confirmed 2026-12-17. Lock owner/until and receiver audit count not independently supplied; verify separately if required.
- [ ] Separate test with interrupted connection/timeout: `LAST_ERROR='DELIVERY_EXCEPTION'`, `TRANSIENT_FIRST_AT` populated, but no invented HTTP response status.
- [ ] Separate mixed `503 -> 404 -> 503` scenario: original `TRANSIENT_FIRST_AT` remains unchanged while existing 404 streak/time-window logic behaves independently.
- [x] **RETRY.2B.4 — PASS, operator-reported 2026-12-17.** With Windows 1 active, three controlled HTTP `503` attempts left the event `PENDING` and preserved exactly `TRANSIENT_FIRST_AT=2026-12-17 13:42:45.021 -03:00` across all three. Windows 1 was stopped and restarted **before `NEXT_ATTEMPT_AT`**; after the restart the event was processed successfully in eSegTrab and the Keycloak Outbox changed to `DELIVERED` / HTTP `204`. `TRANSIENT_FIRST_AT` remained exactly `2026-12-17 13:42:45.021 -03:00` after delivery. This proves single-node restart durability / normal pending recovery, **not** an interrupted in-flight lease, multi-node takeover or 24-hour timeout behavior. Exact `EVENT_ID`, SQL snapshot, and receiver audit rows not supplied.
- [ ] No current code should automatically transition to `FAILED` after 24 hours or deliver a 30-minute alert. Those features belong to RETRY.2C and remain blocked until secure audited replay/reconciliation and real operational notification are available.
- [ ] Check no duplicate business-side access closure, old rows not backfilled, and issuer/signed JWT verification not weakened.


**RETRY.2B.2 — PASS (operator-reported, 2026-12-17):** The Keycloak Oracle Outbox returned PENDING / HTTP 503 on the first simulated failed acknowledgement and DELIVERED / HTTP 204 on the next retry. The `TRANSIENT_FIRST_AT` timestamp remained exactly `17/12/2026 10:45:03.928 -03:00` across both snapshots. This validates first-transient-failure timestamp persistence through successful acknowledgement in the current single-node homologation topology. No user-provided EVENT_ID/full SQL row snapshot for this case; sequential repeated 503, mixed 503/404, process restart, timeout, and alert/replay tests remain pending.


**RETRY.2B.3 attempted, NOT PASSED (operator-reported, 2026-12-17):** Removing/stopping the eSegTrab application in the current environment causes the fronting infrastructure to respond HTTP `404` instead of `503` or a connection exception. The attempt therefore exercises the separate bounded HTTP 404 policy, not the transient 503/transport-failure timestamp path. No claim is made about `TRANSIENT_FIRST_AT` from this attempt. Restore receiver availability and inspect any existing 404 Outbox event read-only before proceeding; do not manually rewrite status/attempt/locks. Next controlled homologation case: test-only receiver deliberately returns HTTP 503 on the first two authenticated POST calls **after the business transaction commits**, then 204 on the third; observe first timestamp preservation across 503/503/204. Disable the injection afterwards.

Suggested read-only snapshot for each phase:

```sql
SELECT EVENT_ID, STATUS, ATTEMPT_COUNT, RETRY_CYCLE,
       TRANSIENT_FIRST_AT, NEXT_ATTEMPT_AT,
       LAST_HTTP_STATUS, LAST_ERROR,
       LOCK_OWNER, LOCK_UNTIL, DELIVERED_AT
FROM KEYCLOAK.KCW_WEBHOOK_OUTBOX
WHERE EVENT_ID = :event_id;
```

Report PASS only after actual Oracle 19c evidence. CI success alone is **not** Oracle homologation, and the PR stays draft.

## SQL schema consistency preflight (required before enabling)

The initial table and database service must match the Oracle adapter. In this homologation environment the operator confirmed that all 21 expected columns exist, and one delivery completed. **Every new environment must independently verify schema and database-service alignment before activation.** A Maven build does not validate SQL table structure.

Run these read-only statements against the **same database/service used by the Keycloak datasource**:

```sql
SELECT SYS_CONTEXT('USERENV','CURRENT_SCHEMA') AS CURRENT_SCHEMA,
       SYS_CONTEXT('USERENV','DB_NAME') AS DATABASE_NAME
FROM DUAL;

SELECT OWNER, TABLE_NAME
FROM ALL_TABLES
WHERE OWNER = 'KEYCLOAK' AND TABLE_NAME = 'KCW_WEBHOOK_OUTBOX';

SELECT COLUMN_ID, COLUMN_NAME, DATA_TYPE, NULLABLE, DATA_DEFAULT
FROM ALL_TAB_COLUMNS
WHERE OWNER='KEYCLOAK' AND TABLE_NAME='KCW_WEBHOOK_OUTBOX'
ORDER BY COLUMN_ID;

SELECT COUNT(*) AS TOTAL
FROM KEYCLOAK.KCW_WEBHOOK_OUTBOX;
```

The experimental adapter currently references extra columns such as `REALM_NAME`, `ENDPOINT_URL`, `TIMEOUT_MS`, `MAX_ATTEMPTS_PER_CYCLE`, `UPDATED_AT`, `LAST_HTTP_STATUS` and `RETRY_CYCLE`. These **must not be presumed to exist** in the first migration. Do not change schema manually or run ALTER TABLE before producing a reviewed migration (or adjusting the adapter to the original schema).

If the poller reports a JDBC error code, investigate its Oracle `ORA-` meaning before assuming the cause. An `SQLGrammarException` alone cannot distinguish missing objects, columns or permissions.

## Read-only monitoring SQL

```sql
SELECT STATUS, COUNT(*) AS TOTAL
FROM KEYCLOAK.KCW_WEBHOOK_OUTBOX
GROUP BY STATUS ORDER BY STATUS;

SELECT EVENT_ID, EVENT_TYPE, CLIENT_ID, STATUS,
       ATTEMPT_COUNT, RETRY_CYCLE, NEXT_ATTEMPT_AT,
       LOCK_UNTIL, LAST_HTTP_STATUS, LAST_ERROR
FROM KEYCLOAK.KCW_WEBHOOK_OUTBOX
WHERE STATUS <> 'DELIVERED'
ORDER BY CREATED_AT DESC
FETCH FIRST 50 ROWS ONLY;
```

Never publish the contents of `PAYLOAD_JSON` or the signed JWT in a public GitHub Actions log or issue.

## Blocking release criteria

- Successful Maven/CI verification against 26.7.4 and 26.8.2.
- Actual transaction/rollback and multi-node/lease tests with Oracle 19c.
- Receiver validates signatures, audience, issuer, expiry and event idempotency.
- Database-error operational policy explicitly approved (a failing INSERT may block urgent role revocation).
- Performance, queue backlog monitoring and retention strategy approved.
- README matches the final behavior and version.
- Explicit owner approval for PR merge, then a separate approval for production activation.
