package com.leandrosf.keycloak.clientwebhook.config;

import org.keycloak.models.RealmModel;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Realm-scoped storage foundation for operational alert email recipients.
 * All access is through the explicit RealmModel argument, never through master.
 *
 * Deliberately NOT an unauthenticated REST endpoint. An eventual admin route
 * must enforce realm-specific read/write permissions and audit modifications.
 */
public final class ClientWebhookRealmAlertConfigRepository {
    public static final String RECIPIENTS_ATTRIBUTE =
            "client-webhook.alerts.recipients.v1";

    private ClientWebhookRealmAlertConfigRepository() {}

    public static List<String> findRecipients(RealmModel realm) {
        Objects.requireNonNull(realm, "realm");
        return ClientWebhookAlertRecipients.decode(
                realm.getAttribute(RECIPIENTS_ATTRIBUTE));
    }

    /**
     * Use only from a validated, authorized admin write in a Keycloak transaction.
     * Empty collection clears the configuration. Does not send or enable alerts.
     */
    public static void saveRecipients(RealmModel realm, Collection<String> recipients) {
        Objects.requireNonNull(realm, "realm");
        String encoded = ClientWebhookAlertRecipients.encode(recipients);
        if (encoded.isEmpty()) {
            realm.removeAttribute(RECIPIENTS_ATTRIBUTE);
        } else {
            realm.setAttribute(RECIPIENTS_ATTRIBUTE, encoded);
        }
    }
}
