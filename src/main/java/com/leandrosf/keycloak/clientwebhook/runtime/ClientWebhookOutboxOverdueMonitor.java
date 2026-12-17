package com.leandrosf.keycloak.clientwebhook.runtime;

import org.jboss.logging.Logger;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Read-only overdue detection for the opt-in Outbox. Runs independently of
 * delivery so a failed/slow monitoring query cannot block a delivery poll.
 *
 * Logs are a detection signal only. Operational notification/routing,
 * acknowledgement and durable suppression are NOT implemented here.
 */
final class ClientWebhookOutboxOverdueMonitor implements AutoCloseable {
    static final int ALERT_AFTER_MINUTES = 30;
    static final int SCAN_EVERY_MINUTES = 5;
    static final int REPEAT_WARNING_MINUTES = 30;

    private static final Logger LOG = Logger.getLogger(ClientWebhookOutboxOverdueMonitor.class);
    private static final long WARN_INTERVAL_NANOS =
            TimeUnit.MINUTES.toNanos(REPEAT_WARNING_MINUTES);

    private final KeycloakSessionFactory sessions;
    private final ClientWebhookOutboxStore store;
    private final ScheduledExecutorService scheduler;
    private long lastWarningNanos = Long.MIN_VALUE;
    private boolean previouslyOverdue;
    private long previous24hCount;

    ClientWebhookOutboxOverdueMonitor(KeycloakSessionFactory sessions,
                                      ClientWebhookOutboxStore store) {
        this.sessions = sessions;
        this.store = store;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "kcw-outbox-overdue");
            thread.setDaemon(true);
            return thread;
        });
    }

    void start() {
        scheduler.scheduleWithFixedDelay(this::scanSafely,
                30, TimeUnit.MINUTES.toSeconds(SCAN_EVERY_MINUTES), TimeUnit.SECONDS);
    }

    private void scanSafely() {
        try {
            ClientWebhookOutboxStore.OverdueSnapshot snapshot;
            try (KeycloakSession session = sessions.create()) {
                session.getTransactionManager().begin();
                try {
                    snapshot = store.summarizeOverdue(session);
                    session.getTransactionManager().commit();
                } catch (RuntimeException | Error ex) {
                    if (session.getTransactionManager().isActive()) {
                        session.getTransactionManager().rollback();
                    }
                    throw ex;
                }
            }
            logSnapshot(snapshot, System.nanoTime());
        } catch (Exception ex) {
            ClientWebhookOutboxSqlDiagnostic.Detail d =
                    ClientWebhookOutboxSqlDiagnostic.from(ex);
            LOG.errorf("OUTBOX_OVERDUE_MONITOR_ERROR exception=%s jdbcCode=%d sqlState=%s "
                            + "(delivery worker remains independent)",
                    d.exceptionType(), d.vendorCode(), d.sqlState());
        }
    }

    /** Package-visible deterministic decision logic for pure unit tests. */
    void logSnapshot(ClientWebhookOutboxStore.OverdueSnapshot snapshot, long nowNanos) {
        if (snapshot.overdue30Minutes() == 0) {
            if (previouslyOverdue) {
                LOG.info("OUTBOX_OVERDUE_CLEARED detection_only=true overdue30m=0");
            }
            previouslyOverdue = false;
            previous24hCount = 0;
            lastWarningNanos = Long.MIN_VALUE;
            return;
        }

        if (warningRequired(snapshot, previouslyOverdue, previous24hCount,
                lastWarningNanos, nowNanos)) {
            LOG.warnf("OUTBOX_OVERDUE_TRANSIENT_30M detection_only=true "
                            + "overdue30m=%d overdue24h=%d "
                            + "operator_notification=NOT_CONFIGURED",
                    snapshot.overdue30Minutes(), snapshot.overdue24Hours());
            lastWarningNanos = nowNanos;
        }
        previouslyOverdue = true;
        previous24hCount = snapshot.overdue24Hours();
    }

    /** Pure alert emission policy: first observation, 24h escalation, or 30m reminder. */
    static boolean warningRequired(ClientWebhookOutboxStore.OverdueSnapshot snapshot,
                                   boolean previouslyOverdue, long previous24hCount,
                                   long lastWarningNanos, long nowNanos) {
        return snapshot.overdue30Minutes() > 0 && (!previouslyOverdue
                || snapshot.overdue24Hours() > previous24hCount
                || lastWarningNanos == Long.MIN_VALUE
                || nowNanos - lastWarningNanos >= WARN_INTERVAL_NANOS);
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
