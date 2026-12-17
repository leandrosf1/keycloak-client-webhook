package com.leandrosf.keycloak.clientwebhook.runtime;

/**
 * Bounded backoff for a durable Outbox. Retries are not discarded when one cycle ends.
 * This class has no dependency on Keycloak runtime and is safe to unit test.
 */
public final class ClientWebhookOutboxRetryPolicy {
    /** Approved transient-error backoff cap; HTTP 404 keeps its existing retry schedule. */
    public static final long TRANSIENT_MAX_DELAY_SECONDS = 15L * 60L;

    private ClientWebhookOutboxRetryPolicy() {}

    /** A legacy persisted event with maxCycles=0 keeps the former terminal-404 behavior. */
    public static boolean retry404(int previousConsecutive404, int attemptsPerCycle,
                                   int max404Cycles, boolean windowExpired) {
        if (previousConsecutive404 < 0 || attemptsPerCycle < 1 || attemptsPerCycle > 5
                || max404Cycles < 0 || max404Cycles > 3) {
            throw new IllegalArgumentException("Invalid HTTP 404 retry policy");
        }
        return max404Cycles > 0 && !windowExpired
                && (long) previousConsecutive404 + 1 < (long) attemptsPerCycle * max404Cycles;
    }

    /** Only these retry reasons represent transport/transient HTTP failures. */
    public static boolean isTransientRetryReason(String reason) {
        return "RETRYABLE_HTTP_STATUS".equals(reason)
                || "DELIVERY_EXCEPTION".equals(reason);
    }

    /** Cap HTTP 408/429/5xx and network-error retries without changing bounded 404 timing. */
    public static long transientDelaySeconds(int attemptCount, int perCycle) {
        return Math.min(TRANSIENT_MAX_DELAY_SECONDS, delaySeconds(attemptCount, perCycle));
    }

    public static long delaySeconds(int attemptCount, int perCycle) {
        if (attemptCount < 1 || perCycle < 1) {
            throw new IllegalArgumentException("Invalid attempts");
        }
        int withinCycle = (attemptCount - 1) % perCycle;
        int completedCycles = attemptCount / perCycle;
        if (withinCycle < perCycle - 1) {
            return Math.min(300L, 15L << Math.min(withinCycle, 4));
        }
        return Math.min(86400L, 300L << Math.min(completedCycles - 1, 9));
    }
}
