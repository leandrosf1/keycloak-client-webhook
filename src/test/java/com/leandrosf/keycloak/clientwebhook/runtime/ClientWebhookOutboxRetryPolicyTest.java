package com.leandrosf.keycloak.clientwebhook.runtime;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ClientWebhookOutboxRetryPolicyTest {
    @Test void retriesThreeAttemptsThenStartsNewCycle() {
        assertEquals(15, ClientWebhookOutboxRetryPolicy.delaySeconds(1, 3));
        assertEquals(30, ClientWebhookOutboxRetryPolicy.delaySeconds(2, 3));
        assertEquals(300, ClientWebhookOutboxRetryPolicy.delaySeconds(3, 3));
        assertEquals(15, ClientWebhookOutboxRetryPolicy.delaySeconds(4, 3));
        assertEquals(600, ClientWebhookOutboxRetryPolicy.delaySeconds(6, 3));
    }

    @Test void singletonCyclesAndMaximumBackoff() {
        assertEquals(300, ClientWebhookOutboxRetryPolicy.delaySeconds(1, 1));
        assertEquals(86400, ClientWebhookOutboxRetryPolicy.delaySeconds(999, 3));
    }

    @Test void transientBackoffRetainsInitialDelaysAndCapsLongOutages() {
        assertEquals(15, ClientWebhookOutboxRetryPolicy.transientDelaySeconds(1, 3));
        assertEquals(30, ClientWebhookOutboxRetryPolicy.transientDelaySeconds(2, 3));
        assertEquals(300, ClientWebhookOutboxRetryPolicy.transientDelaySeconds(3, 3));
        assertEquals(15, ClientWebhookOutboxRetryPolicy.transientDelaySeconds(4, 3));
        assertEquals(600, ClientWebhookOutboxRetryPolicy.transientDelaySeconds(6, 3));
        assertEquals(900, ClientWebhookOutboxRetryPolicy.transientDelaySeconds(9, 3));
        assertEquals(900, ClientWebhookOutboxRetryPolicy.transientDelaySeconds(12, 3));
        assertEquals(900, ClientWebhookOutboxRetryPolicy.transientDelaySeconds(999, 3));
    }

    @Test void transientLimitDoesNotModifyHttp404BackoffOrCycleConfiguration() {
        assertEquals(1200, ClientWebhookOutboxRetryPolicy.delaySeconds(9, 3));
        assertEquals(86400, ClientWebhookOutboxRetryPolicy.delaySeconds(999, 3));
        assertEquals(300, ClientWebhookOutboxRetryPolicy.transientDelaySeconds(1, 1));
        assertEquals(600, ClientWebhookOutboxRetryPolicy.transientDelaySeconds(2, 1));
        assertEquals(900, ClientWebhookOutboxRetryPolicy.transientDelaySeconds(3, 1));
        assertEquals(900, ClientWebhookOutboxRetryPolicy.transientDelaySeconds(100, 5));
        assertThrows(IllegalArgumentException.class,
                () -> ClientWebhookOutboxRetryPolicy.transientDelaySeconds(0, 3));
        assertThrows(IllegalArgumentException.class,
                () -> ClientWebhookOutboxRetryPolicy.transientDelaySeconds(1, 0));
    }

    @Test void transientFirstFailureReasonClassificationIsStrict() {
        assertTrue(ClientWebhookOutboxRetryPolicy.isTransientRetryReason("RETRYABLE_HTTP_STATUS"));
        assertTrue(ClientWebhookOutboxRetryPolicy.isTransientRetryReason("DELIVERY_EXCEPTION"));
        assertFalse(ClientWebhookOutboxRetryPolicy.isTransientRetryReason("RETRYABLE_HTTP_404"));
        assertFalse(ClientWebhookOutboxRetryPolicy.isTransientRetryReason("HTTP_404_RETRY_EXHAUSTED"));
        assertFalse(ClientWebhookOutboxRetryPolicy.isTransientRetryReason("PERMANENT_HTTP_STATUS"));
        assertFalse(ClientWebhookOutboxRetryPolicy.isTransientRetryReason("INVALID_STORED_EVENT"));
        assertFalse(ClientWebhookOutboxRetryPolicy.isTransientRetryReason(null));
        assertFalse(ClientWebhookOutboxRetryPolicy.isTransientRetryReason(""));
    }

    @Test void retry404OnlyUntilThirdCycleCompletes() {
        for (int previous = 0; previous < 8; previous++) {
            assertTrue(ClientWebhookOutboxRetryPolicy.retry404(previous, 3, 3, false),
                    "404 attempt " + (previous + 1) + " should remain PENDING");
        }
        assertFalse(ClientWebhookOutboxRetryPolicy.retry404(8, 3, 3, false),
                "ninth consecutive 404 must transition to FAILED");
    }

    @Test void retry404HonorsOneCycleAndFiveAttemptsPerCycle() {
        assertTrue(ClientWebhookOutboxRetryPolicy.retry404(1, 3, 1, false));
        assertFalse(ClientWebhookOutboxRetryPolicy.retry404(2, 3, 1, false));
        assertTrue(ClientWebhookOutboxRetryPolicy.retry404(13, 5, 3, false));
        assertFalse(ClientWebhookOutboxRetryPolicy.retry404(14, 5, 3, false));
        assertFalse(ClientWebhookOutboxRetryPolicy.retry404(0, 3, 0, false),
                "old persisted rows must retain permanent-404 semantics");
    }

    @Test void retry404DeadlineAndConsecutiveReset() {
        assertFalse(ClientWebhookOutboxRetryPolicy.retry404(0, 3, 3, true));
        assertFalse(ClientWebhookOutboxRetryPolicy.retry404(8, 3, 3, true));
        assertTrue(ClientWebhookOutboxRetryPolicy.retry404(0, 3, 3, false),
                "intervening non-404 retry resets the consecutive 404 window");
    }

    @Test void retry404RejectsUnboundedOrInvalidConfiguration() {
        assertThrows(IllegalArgumentException.class,
                () -> ClientWebhookOutboxRetryPolicy.retry404(0, 0, 3, false));
        assertThrows(IllegalArgumentException.class,
                () -> ClientWebhookOutboxRetryPolicy.retry404(0, 6, 3, false));
        assertThrows(IllegalArgumentException.class,
                () -> ClientWebhookOutboxRetryPolicy.retry404(0, 3, 4, false));
        assertThrows(IllegalArgumentException.class,
                () -> ClientWebhookOutboxRetryPolicy.retry404(-1, 3, 3, false));
    }

    @Test void invalidCountsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> ClientWebhookOutboxRetryPolicy.delaySeconds(0, 3));
        assertThrows(IllegalArgumentException.class, () -> ClientWebhookOutboxRetryPolicy.delaySeconds(1, 0));
    }
}
