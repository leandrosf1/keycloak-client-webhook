package com.leandrosf.keycloak.clientwebhook.runtime;

import com.leandrosf.keycloak.clientwebhook.config.ClientWebhookConfig;
import com.leandrosf.keycloak.clientwebhook.config.ClientWebhookConfigKeys;
import com.leandrosf.keycloak.clientwebhook.model.ClientWebhookPayload;
import jakarta.persistence.EntityManager;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;

import java.sql.Clob;
import java.sql.SQLException;
import java.util.List;

/**
 * Oracle 19c implementation of the optional Outbox store. SQL is restricted to
 * KEYCLOAK.KCW_WEBHOOK_OUTBOX and executes inside the caller's transaction.
 */
public final class OracleClientWebhookOutboxStore implements ClientWebhookOutboxStore {
    private static final String TABLE = "KEYCLOAK.KCW_WEBHOOK_OUTBOX";
    private static final int MAX_JSON_BYTES = ClientWebhookOutboxPayloadCodec.MAX_JSON_BYTES;
    private static final int HTTP_404_WINDOW_SECONDS = ClientWebhookConfigKeys.HTTP_404_RETRY_WINDOW_SECONDS;

    private static EntityManager em(KeycloakSession session) {
        JpaConnectionProvider provider = session.getProvider(JpaConnectionProvider.class);
        if (provider == null) throw new IllegalStateException("Keycloak JPA connection unavailable");
        return provider.getEntityManager();
    }

    @Override
    public void append(KeycloakSession session, String realmId, ClientWebhookConfig config,
                       ClientWebhookPayload payload, String issuer) {
        if (realmId == null || realmId.isBlank() || issuer == null || issuer.isBlank()
                || payload == null || payload.user() == null
                || payload.user().id() == null || payload.user().username() == null
                || payload.user().username().isBlank()) {
            throw new IllegalArgumentException("Incomplete webhook Outbox event");
        }
        if (config.http404MaxCycles() < ClientWebhookConfigKeys.MIN_HTTP_404_MAX_CYCLES
                || config.http404MaxCycles() > ClientWebhookConfigKeys.MAX_HTTP_404_MAX_CYCLES) {
            throw new IllegalArgumentException("Invalid HTTP 404 cycle limit");
        }
        // The codec enforces data minimization and the Oracle binding limit.
        String json = ClientWebhookOutboxPayloadCodec.encode(payload, issuer);
        em(session).createNativeQuery("INSERT INTO " + TABLE + " ("
                + "EVENT_ID,REALM_ID,REALM_NAME,CLIENT_ID,USER_ID,EVENT_TYPE,"
                + "ENDPOINT_URL,TIMEOUT_MS,MAX_ATTEMPTS_PER_CYCLE,HTTP_404_MAX_CYCLES,PAYLOAD_JSON) "
                + "VALUES (:eventId,:realmId,:realmName,:clientId,:userId,:eventType,"
                + ":url,:timeout,:maxAttempts,:max404Cycles,TO_CLOB(:json))")
                .setParameter("eventId", payload.eventId())
                .setParameter("realmId", realmId)
                .setParameter("realmName", payload.realm())
                .setParameter("clientId", payload.client().clientId())
                .setParameter("userId", payload.user().id())
                .setParameter("eventType", payload.eventType())
                .setParameter("url", config.url().toString())
                .setParameter("timeout", config.timeoutMs())
                .setParameter("maxAttempts", config.maxAttempts())
                .setParameter("max404Cycles", config.http404MaxCycles())
                .setParameter("json", json)
                .executeUpdate();
    }

    /**
     * Counts overdue transient failures only; never reads or logs webhook payload,
     * identity or JWT. Runs in the monitor's separate read-only transaction.
     */
    @Override
    public OverdueSnapshot summarizeOverdue(KeycloakSession session) {
        Object[] row = (Object[]) em(session).createNativeQuery(
                "SELECT COUNT(*), COALESCE(SUM(CASE WHEN "
                + "TRANSIENT_FIRST_AT <= SYSTIMESTAMP-NUMTODSINTERVAL(24,'HOUR') "
                + "THEN 1 ELSE 0 END),0) "
                + "FROM " + TABLE + " WHERE STATUS IN ('PENDING','PROCESSING') "
                + "AND TRANSIENT_FIRST_AT IS NOT NULL "
                + "AND TRANSIENT_FIRST_AT <= SYSTIMESTAMP-NUMTODSINTERVAL(30,'MINUTE')")
                .getSingleResult();
        return new OverdueSnapshot(((Number) row[0]).longValue(),
                ((Number) row[1]).longValue());
    }

    @SuppressWarnings("unchecked")
    @Override
    public List<String> findDueIds(KeycloakSession session, int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid batch limit");
        return em(session).createNativeQuery("SELECT EVENT_ID FROM (SELECT EVENT_ID FROM " + TABLE
                + " WHERE (STATUS='PENDING' AND NEXT_ATTEMPT_AT <= SYSTIMESTAMP)"
                + " OR (STATUS='PROCESSING' AND LOCK_UNTIL < SYSTIMESTAMP)"
                + " ORDER BY NEXT_ATTEMPT_AT, CREATED_AT) WHERE ROWNUM <= :batch")
                .setParameter("batch", limit).getResultList();
    }

    @Override
    public ClaimedEvent claim(KeycloakSession session, String id, String owner, int leaseSeconds) {
        if (leaseSeconds < 90 || leaseSeconds > 3600 || owner == null || owner.isBlank()) {
            throw new IllegalArgumentException("Invalid Outbox claim");
        }
        int updated = em(session).createNativeQuery("UPDATE " + TABLE + " SET "
                + "STATUS='PROCESSING', LOCK_OWNER=:owner,"
                + "LOCK_UNTIL=SYSTIMESTAMP+NUMTODSINTERVAL(:leaseSecs,'SECOND'),"
                + "ATTEMPT_COUNT=ATTEMPT_COUNT+CASE WHEN HTTP_404_STREAK>0 "
                + "AND HTTP_404_FIRST_AT IS NOT NULL "
                + "AND HTTP_404_FIRST_AT+NUMTODSINTERVAL(:windowSeconds,'SECOND')<=SYSTIMESTAMP "
                + "THEN 0 ELSE 1 END,UPDATED_AT=SYSTIMESTAMP "
                + "WHERE EVENT_ID=:id AND ("
                + "(STATUS='PENDING' AND NEXT_ATTEMPT_AT<=SYSTIMESTAMP)"
                + " OR (STATUS='PROCESSING' AND LOCK_UNTIL<SYSTIMESTAMP))")
                .setParameter("owner", owner).setParameter("leaseSecs", leaseSeconds)
                .setParameter("windowSeconds", HTTP_404_WINDOW_SECONDS)
                .setParameter("id", id).executeUpdate();
        if (updated == 0) return null;
        if (updated != 1) throw new IllegalStateException("Outbox claim affected multiple events");
        Object[] row = (Object[]) em(session).createNativeQuery(
                "SELECT EVENT_ID,REALM_ID,REALM_NAME,CLIENT_ID,ENDPOINT_URL,"
                + "TIMEOUT_MS,MAX_ATTEMPTS_PER_CYCLE,ATTEMPT_COUNT,PAYLOAD_JSON,"
                + "HTTP_404_MAX_CYCLES,HTTP_404_STREAK,"
                + "CASE WHEN HTTP_404_STREAK>0 AND HTTP_404_FIRST_AT IS NOT NULL "
                + "AND HTTP_404_FIRST_AT+NUMTODSINTERVAL(:windowSeconds,'SECOND')<=SYSTIMESTAMP "
                + "THEN 1 ELSE 0 END "
                + "FROM " + TABLE + " WHERE EVENT_ID=:id AND LOCK_OWNER=:owner "
                + "AND STATUS='PROCESSING'")
                .setParameter("id", id).setParameter("owner", owner)
                .setParameter("windowSeconds", HTTP_404_WINDOW_SECONDS).getSingleResult();
        // Do not parse JSON during a claim transaction. Malformed entries can be
        // marked FAILED by the worker instead of becoming permanently stuck.
        return new ClaimedEvent((String) row[0], (String) row[1], (String) row[2],
                (String) row[3], (String) row[4], ((Number) row[5]).intValue(),
                ((Number) row[6]).intValue(), ((Number) row[7]).intValue(),
                clobString(row[8]), ((Number) row[9]).intValue(),
                ((Number) row[10]).intValue(), ((Number) row[11]).intValue() != 0);
    }

    private static String clobString(Object raw) {
        if (raw instanceof String s) return s;
        if (raw instanceof Clob c) {
            try {
                long length = c.length();
                if (length > MAX_JSON_BYTES) throw new IllegalStateException("Outbox JSON too large");
                return c.getSubString(1, (int) length);
            } catch (SQLException e) {
                throw new IllegalStateException("Unable to read Outbox JSON", e);
            }
        }
        throw new IllegalStateException("Unsupported Oracle CLOB value");
    }

    @Override
    public boolean markDelivered(KeycloakSession session, ClaimedEvent e, String owner, int status) {
        return em(session).createNativeQuery("UPDATE " + TABLE + " SET STATUS='DELIVERED',"
                + "LOCK_OWNER=NULL,LOCK_UNTIL=NULL,DELIVERED_AT=SYSTIMESTAMP,"
                + "LAST_HTTP_STATUS=:http,LAST_ERROR=NULL,UPDATED_AT=SYSTIMESTAMP "
                + ClientWebhookOutboxClaimFence.WHERE_CURRENT_CLAIM)
                .setParameter("http", status).setParameter("id", e.eventId())
                .setParameter("owner", owner).setParameter("attemptCount", e.attemptCount())
                .executeUpdate() == 1;
    }

    @Override
    public boolean markRetry(KeycloakSession session, ClaimedEvent e, String owner,
                             Integer http, long delaySeconds, String reason) {
        return finish(session, e, owner, "PENDING", http, delaySeconds, reason);
    }

    @Override
    public boolean markFailed(KeycloakSession session, ClaimedEvent e, String owner,
                              Integer http, String reason) {
        return finish(session, e, owner, "FAILED", http, 0L, reason);
    }

    private boolean finish(KeycloakSession session, ClaimedEvent e, String owner,
                           String status, Integer http, long delay, String reason) {
        if (delay < 0 || delay > 86400) throw new IllegalArgumentException("Invalid retry delay");
        String safe = reason == null ? "UNKNOWN" : reason.replaceAll("[^A-Z0-9_]", "_");
        if (safe.length() > 100) safe = safe.substring(0, 100);
        // Capture the first transient failure in the SAME fenced transaction as
        // PENDING. Never reset it on a 404, terminal result or successful delivery.
        boolean transientRetry = "PENDING".equals(status)
                && ClientWebhookOutboxRetryPolicy.isTransientRetryReason(reason);
        return em(session).createNativeQuery("UPDATE " + TABLE + " SET STATUS=:status,"
                + "LOCK_OWNER=NULL,LOCK_UNTIL=NULL,UPDATED_AT=SYSTIMESTAMP,"
                + "TRANSIENT_FIRST_AT=CASE WHEN :transient=1 THEN "
                + "COALESCE(TRANSIENT_FIRST_AT,SYSTIMESTAMP) ELSE TRANSIENT_FIRST_AT END,"
                + "NEXT_ATTEMPT_AT=CASE WHEN :is404=1 THEN "
                + "LEAST(SYSTIMESTAMP+NUMTODSINTERVAL(:delay,'SECOND'),"
                + "COALESCE(HTTP_404_FIRST_AT,SYSTIMESTAMP)"
                + "+NUMTODSINTERVAL(:windowSeconds,'SECOND')) "
                + "ELSE SYSTIMESTAMP+NUMTODSINTERVAL(:delay,'SECOND') END,"
                + "HTTP_404_STREAK=CASE WHEN :is404=1 THEN HTTP_404_STREAK+1 "
                + "WHEN :terminal404=1 THEN HTTP_404_STREAK+1 "
                + "WHEN :status='PENDING' THEN 0 ELSE HTTP_404_STREAK END,"
                + "HTTP_404_FIRST_AT=CASE WHEN :is404=1 OR :terminal404=1 "
                + "THEN COALESCE(HTTP_404_FIRST_AT,SYSTIMESTAMP) "
                + "WHEN :status='PENDING' THEN NULL ELSE HTTP_404_FIRST_AT END,"
                + "LAST_HTTP_STATUS=CASE WHEN :http=0 THEN NULL ELSE :http END,"
                + "LAST_ERROR=:reason,"
                + "RETRY_CYCLE=RETRY_CYCLE+CASE WHEN :cycle=1 THEN 1 ELSE 0 END "
                + ClientWebhookOutboxClaimFence.WHERE_CURRENT_CLAIM)
                .setParameter("status", status).setParameter("delay", delay)
                .setParameter("http", http == null ? 0 : http)
                .setParameter("reason", safe)
                .setParameter("transient", transientRetry ? 1 : 0)
                .setParameter("is404", "RETRYABLE_HTTP_404".equals(reason) ? 1 : 0)
                .setParameter("terminal404", "HTTP_404_RETRY_EXHAUSTED".equals(reason) ? 1 : 0)
                .setParameter("windowSeconds", HTTP_404_WINDOW_SECONDS)
                .setParameter("cycle", e.attemptCount() % e.maxAttemptsPerCycle() == 0 ? 1 : 0)
                .setParameter("id", e.eventId())
                .setParameter("owner", owner).setParameter("attemptCount", e.attemptCount())
                .executeUpdate() == 1;
    }
}
