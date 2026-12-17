package com.leandrosf.keycloak.clientwebhook.runtime;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ClientWebhookOutboxOverdueMonitorTest {

    @Test
    void normalAndResolvedEventsDoNotWarn() {
        ClientWebhookOutboxStore.OverdueSnapshot empty =
                new ClientWebhookOutboxStore.OverdueSnapshot(0, 0);
        assertFalse(ClientWebhookOutboxOverdueMonitor.warningRequired(
                empty, false, 0, Long.MIN_VALUE, 0));
        assertFalse(ClientWebhookOutboxOverdueMonitor.warningRequired(
                empty, true, 0, 1, TimeUnit.HOURS.toNanos(1)));
    }

    @Test
    void warnAtFirstDetectionThenRepeatAfterThirtyMinutes() {
        ClientWebhookOutboxStore.OverdueSnapshot aged =
                new ClientWebhookOutboxStore.OverdueSnapshot(2, 0);
        long first = TimeUnit.MINUTES.toNanos(40);

        assertTrue(ClientWebhookOutboxOverdueMonitor.warningRequired(
                aged, false, 0, Long.MIN_VALUE, first));
        assertFalse(ClientWebhookOutboxOverdueMonitor.warningRequired(
                aged, true, 0, first, first + TimeUnit.MINUTES.toNanos(29)));
        assertTrue(ClientWebhookOutboxOverdueMonitor.warningRequired(
                aged, true, 0, first, first + TimeUnit.MINUTES.toNanos(30)));
    }

    @Test
    void escalatingToTwentyFourHoursOverridesReminderInterval() {
        ClientWebhookOutboxStore.OverdueSnapshot critical =
                new ClientWebhookOutboxStore.OverdueSnapshot(2, 1);
        assertTrue(ClientWebhookOutboxOverdueMonitor.warningRequired(
                critical, true, 0, 1000, 2000));
        assertFalse(ClientWebhookOutboxOverdueMonitor.warningRequired(
                critical, true, 1, 1000, 2000));
    }

    @Test
    void invalidCountsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new ClientWebhookOutboxStore.OverdueSnapshot(-1, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new ClientWebhookOutboxStore.OverdueSnapshot(0, 1));
    }
}
