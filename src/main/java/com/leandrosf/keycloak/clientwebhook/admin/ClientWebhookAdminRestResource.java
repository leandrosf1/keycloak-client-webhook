package com.leandrosf.keycloak.clientwebhook.admin;

import com.leandrosf.keycloak.clientwebhook.config.ClientWebhookAlertRecipients;
import com.leandrosf.keycloak.clientwebhook.config.ClientWebhookRealmAlertConfigRepository;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.keycloak.events.admin.OperationType;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.services.resources.admin.AdminEventBuilder;
import org.keycloak.services.resources.admin.fgap.AdminPermissionEvaluator;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * Settings-only administration. All requests require Keycloak's regular
 * realm-scoped admin authorization, not roles inferred from the master realm.
 *
 * No email is sent and no Outbox rows are read or updated by these endpoints.
 */
public final class ClientWebhookAdminRestResource {
    private final RealmModel realm;
    private final AdminPermissionEvaluator auth;
    private final BiConsumer<Integer, Integer> auditChange;

    public ClientWebhookAdminRestResource(KeycloakSession session, RealmModel realm,
                                          AdminPermissionEvaluator auth,
                                          AdminEventBuilder adminEvent) {
        this(realm, auth, auditAction(session, adminEvent));
    }

    /** Package-scoped seam for authorization/auditing unit tests. */
    ClientWebhookAdminRestResource(RealmModel realm, AdminPermissionEvaluator auth,
                                    BiConsumer<Integer, Integer> auditChange) {
        this.realm = Objects.requireNonNull(realm, "realm");
        this.auth = Objects.requireNonNull(auth, "auth");
        this.auditChange = Objects.requireNonNull(auditChange, "auditChange");
    }

    private static BiConsumer<Integer, Integer> auditAction(
            KeycloakSession session, AdminEventBuilder adminEvent) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(adminEvent, "adminEvent");
        return (previousCount, updatedCount) -> adminEvent.operation(OperationType.UPDATE)
                .resource("CLIENT_WEBHOOK_ALERT_RECIPIENTS")
                .resourcePath(session.getContext().getUri())
                .representation(Map.of("previousCount", previousCount, "updatedCount", updatedCount))
                .success();
    }

    /** Response body contains only addresses configured in this realm. */
    public record RecipientsSettings(List<String> recipients) {}

    @GET
    @Path("recipients")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getRecipients() {
        return Response.ok(readRecipientSettings())
                .header("Cache-Control", "no-store")
                .build();
    }

    /** Authorization and storage separated so the JAX-RS adapter remains testable
     * without a running Keycloak / RESTEasy container. */
    RecipientsSettings readRecipientSettings() {
        auth.realm().requireViewRealm();
        return new RecipientsSettings(
                ClientWebhookRealmAlertConfigRepository.findRecipients(realm));
    }

    @PUT
    @Path("recipients")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateRecipients(RecipientsSettings request) {
        try {
            applyRecipientSettings(request);
        } catch (IllegalArgumentException ex) {
            throw new BadRequestException("Invalid alert recipient configuration");
        }
        return Response.noContent().header("Cache-Control", "no-store").build();
    }

    void applyRecipientSettings(RecipientsSettings request) {
        auth.realm().requireManageRealm();
        if (request == null || request.recipients() == null) {
            throw new IllegalArgumentException("Recipient list is required");
        }

        // Fully validate and read previous state before writing anything.
        List<String> normalized = ClientWebhookAlertRecipients.normalize(request.recipients());
        List<String> previous = ClientWebhookRealmAlertConfigRepository.findRecipients(realm);
        ClientWebhookRealmAlertConfigRepository.saveRecipients(realm, normalized);

        // Keycloak's event storage must be enabled and validated in homologation.
        // Record only non-sensitive before/after counts, never the actual addresses.
        auditChange.accept(previous.size(), normalized.size());
    }
}
