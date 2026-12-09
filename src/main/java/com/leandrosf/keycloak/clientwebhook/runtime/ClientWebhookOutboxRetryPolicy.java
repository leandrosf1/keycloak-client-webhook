package com.leandrosf.keycloak.clientwebhook.runtime;

/**
 * Bounded backoff for a durable Outbox. Retries are not discarded when one cycle ends.
 * This class has no dependency on Keycloak runtime and is safe to unit test.
 */
public final class ClientWebhookOutboxRetryPolicy {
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
