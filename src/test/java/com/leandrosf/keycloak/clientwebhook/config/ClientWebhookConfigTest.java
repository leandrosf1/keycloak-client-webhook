package com.leandrosf.keycloak.clientwebhook.config;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ClientWebhookConfigTest {

    @Test
    void legacyConstructorUsesSafeNewEventDefault() {
        ClientWebhookConfig config = new ClientWebhookConfig(
                "component", "java_esegtrab", true, URI.create("https://example.invalid/webhook"),
                Set.of(WebhookEventType.ROLE_REVOKED), Set.of("role_java_esegtrab"),
                5000, 3);
        assertEquals(3, config.maxAttempts());
        assertEquals(3, config.http404MaxCycles());
    }

    @Test
    void perClientCycleLimitIsImmutableAfterConstruction() {
        ClientWebhookConfig config = new ClientWebhookConfig(
                "component", "java_esegtrab", true, URI.create("https://example.invalid/webhook"),
                Set.of(WebhookEventType.ROLE_REVOKED), Set.of("*"),
                5000, 5, 2);
        assertEquals(5, config.maxAttempts());
        assertEquals(2, config.http404MaxCycles());
    }
}
