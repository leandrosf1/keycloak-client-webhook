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

/**
 * Settings-only administration. All requests require Keycloak's regular
 * realm-scoped admin authorization, not roles inferred from the master realm.
 *
 * No email is sent and no Outbox rows are read or updated by these endpoints.
 */
public final class ClientWebhookAdminRestResource {
    private final KeycloakSession session;
    private final RealmModel realm;
    private final AdminPermissionEvaluator auth;
    private final AdminEventBuilder adminEvent;

    public ClientWebhookAdminRestResource(KeycloakSession session, RealmModel realm,
                                          AdminPermissionEvaluator auth,
                                          AdminEventBuilder adminEvent) {
        this.session = Objects.requireNonNull(session, "session");
        this.realm = Objects.requireNonNull(realm, "realm");
        this.auth = Objects.requireNonNull(auth, "auth");
        this.adminEvent = Objects.requireNonNull(adminEvent, "adminEvent");
    }

    /** Response body contains only addresses configured in this realm. */
    public record RecipientsSettings(List<String> recipients) {}

    @GET
    @Path("recipients")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getRecipients() {
        auth.realm().requireViewRealm();
        return Response.ok(new RecipientsSettings(
                        ClientWebhookRealmAlertConfigRepository.findRecipients(realm)))
                .header("Cache-Control", "no-store")
                .build();
    }

    @PUT
    @Path("recipients")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateRecipients(RecipientsSettings request) {
        auth.realm().requireManageRealm();
        if (request == null || request.recipients() == null) {
            throw new BadRequestException("Recipient list is required");
        }

        final List<String> normalized;
        try {
            normalized = ClientWebhookAlertRecipients.normalize(request.recipients());
        } catch (IllegalArgumentException ex) {
            throw new BadRequestException("Invalid alert recipient configuration");
        }

        // Fully validate and read previous state before writing anything.
        List<String> previous = ClientWebhookRealmAlertConfigRepository.findRecipients(realm);
        ClientWebhookRealmAlertConfigRepository.saveRecipients(realm, normalized);

        // No addresses in admin event representation or log: only non-sensitive counts.
        // Keycloak's admin-event persistence must be enabled and checked in homologation.
        adminEvent.operation(OperationType.UPDATE)
                .resource("CLIENT_WEBHOOK_ALERT_RECIPIENTS")
                .resourcePath(session.getContext().getUri())
                .representation(Map.of("previousCount", previous.size(),
                        "updatedCount", normalized.size()))
                .success();

        return Response.noContent().header("Cache-Control", "no-store").build();
    }
}
