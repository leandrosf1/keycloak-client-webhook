-- Oracle 19c / HOMOLOGACAO ONLY / additive migration for OUTBOX-RETRY.2B.
-- MANUAL DBA STEP. NOT executed by the provider JAR, Maven, or Keycloak Liquibase.
-- Apply AFTER the HTTP 404 migration (2026-12-09) and BEFORE deploying any
-- provider JAR whose OracleClientWebhookOutboxStore references TRANSIENT_FIRST_AT.
-- Verify the exact Oracle service/schema and grant paths before proceeding.
-- DDL implicitly commits in Oracle: take backup and use a change window.
-- Do not run this script twice. Do not backfill historical events.
-- The field is initially informational; it does NOT stop retries after 24h.
--
-- Preflight (read-only):
SELECT OWNER, TABLE_NAME FROM ALL_TABLES
WHERE OWNER='KEYCLOAK' AND TABLE_NAME='KCW_WEBHOOK_OUTBOX';

SELECT COLUMN_NAME, DATA_TYPE, NULLABLE
FROM ALL_TAB_COLUMNS
WHERE OWNER='KEYCLOAK' AND TABLE_NAME='KCW_WEBHOOK_OUTBOX'
  AND COLUMN_NAME='TRANSIENT_FIRST_AT';

-- Execute the following DDL ONCE after confirming the column is absent:
ALTER TABLE KEYCLOAK.KCW_WEBHOOK_OUTBOX ADD (
    TRANSIENT_FIRST_AT TIMESTAMP(6) WITH TIME ZONE
);

-- Verification: must report TIMESTAMP(6) WITH TIME ZONE, NULLABLE='Y'.
SELECT COLUMN_NAME, DATA_TYPE, NULLABLE
FROM ALL_TAB_COLUMNS
WHERE OWNER='KEYCLOAK' AND TABLE_NAME='KCW_WEBHOOK_OUTBOX'
  AND COLUMN_NAME='TRANSIENT_FIRST_AT';

-- Read-only functional monitoring (do not log JWT or PAYLOAD_JSON):
-- When implementing alerts, only pending/processing transient events with a
-- populated first failure are candidates. No alerts are installed here.
SELECT EVENT_ID, STATUS, ATTEMPT_COUNT, RETRY_CYCLE,
       TRANSIENT_FIRST_AT, NEXT_ATTEMPT_AT,
       CASE
           WHEN TRANSIENT_FIRST_AT IS NULL THEN 'NO_TRANSIENT_FAILURE'
           WHEN TRANSIENT_FIRST_AT + NUMTODSINTERVAL(86400, 'SECOND')
                <= SYSTIMESTAMP THEN 'AFTER_24H'
           WHEN TRANSIENT_FIRST_AT + NUMTODSINTERVAL(1800, 'SECOND')
                <= SYSTIMESTAMP THEN 'AFTER_30M'
           ELSE 'BEFORE_30M'
       END AS TRANSIENT_AGE_BAND,
       LAST_HTTP_STATUS, LAST_ERROR
FROM KEYCLOAK.KCW_WEBHOOK_OUTBOX
WHERE STATUS IN ('PENDING','PROCESSING')
  AND TRANSIENT_FIRST_AT IS NOT NULL
ORDER BY TRANSIENT_FIRST_AT;

-- Existing rows are left unchanged, even if they have prior retries.
-- No update is made to native Keycloak tables, claim fencing, or retry status.
