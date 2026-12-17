package com.leandrosf.keycloak.clientwebhook.admin;

import com.leandrosf.keycloak.clientwebhook.config.ClientWebhookRealmAlertConfigRepository;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.Test;
import org.keycloak.models.RealmModel;
import org.keycloak.services.resources.admin.fgap.AdminPermissionEvaluator;
import org.keycloak.services.resources.admin.fgap.RealmPermissionEvaluator;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.*;

class ClientWebhookAdminRestResourceTest {
    @Test
    void unauthorisedReaderAndWriterCannotAccessRealmRecipients() {
        RealmModel realm = realm();
        ClientWebhookRealmAlertConfigRepository.saveRecipients(
                realm, List.of("admin1@exemplo.gov.br"));

        ClientWebhookAdminRestResource resource = new ClientWebhookAdminRestResource(
                realm, auth(false, false), (oldCount, newCount) -> fail("audit not expected"));
        assertThrows(SecurityException.class, resource::readRecipientSettings);
        assertThrows(SecurityException.class,
                () -> resource.applyRecipientSettings(new ClientWebhookAdminRestResource.RecipientsSettings(
                        List.of("attacker@exemplo.gov.br"))));
        assertEquals(List.of("admin1@exemplo.gov.br"),
                ClientWebhookRealmAlertConfigRepository.findRecipients(realm));
    }

    @Test
    void readerCannotWriteEvenWhenAllowedToSeeAddresses() {
        RealmModel realm = realm();
        ClientWebhookAdminRestResource resource = new ClientWebhookAdminRestResource(
                realm, auth(true, false), (a, b) -> fail("audit not expected"));
        assertEquals(List.of(), resource.readRecipientSettings().recipients());
        assertThrows(SecurityException.class,
                () -> resource.applyRecipientSettings(new ClientWebhookAdminRestResource.RecipientsSettings(
                        List.of("admin@exemplo.gov.br"))));
    }

    @Test
    void managerCanSetMultipleRecipientsAndAuditCountsWithoutAddresses() {
        RealmModel portal = realm();
        RealmModel master = realm();
        AtomicReference<List<Integer>> audit = new AtomicReference<>();
        BiConsumer<Integer, Integer> logCounts =
                (previous, updated) -> audit.set(Arrays.asList(previous, updated));

        ClientWebhookAdminRestResource resource =
                new ClientWebhookAdminRestResource(portal, auth(true, true), logCounts);
        resource.applyRecipientSettings(
                new ClientWebhookAdminRestResource.RecipientsSettings(
                        List.of("Admin1@EXEMPLO.GOV.BR", "admin2@exemplo.gov.br",
                                "admin1@exemplo.gov.br")));
        assertEquals(List.of(0, 2), audit.get());
        assertEquals(List.of("admin1@exemplo.gov.br", "admin2@exemplo.gov.br"),
                ClientWebhookRealmAlertConfigRepository.findRecipients(portal));
        assertEquals(List.of(), ClientWebhookRealmAlertConfigRepository.findRecipients(master));

        ClientWebhookAdminRestResource.RecipientsSettings result =
                resource.readRecipientSettings();
        assertEquals(List.of("admin1@exemplo.gov.br", "admin2@exemplo.gov.br"),
                result.recipients());
    }

    @Test
    void invalidRequestDoesNotMutateRealmOrProduceAudit() {
        RealmModel realm = realm();
        ClientWebhookRealmAlertConfigRepository.saveRecipients(realm,
                List.of("admin@exemplo.gov.br"));
        ClientWebhookAdminRestResource resource = new ClientWebhookAdminRestResource(
                realm, auth(true, true), (old, now) -> fail("No audit on invalid input"));
        assertThrows(IllegalArgumentException.class,
                () -> resource.applyRecipientSettings(null));
        assertThrows(IllegalArgumentException.class,
                () -> resource.applyRecipientSettings(
                        new ClientWebhookAdminRestResource.RecipientsSettings(null)));
        assertThrows(IllegalArgumentException.class,
                () -> resource.applyRecipientSettings(
                        new ClientWebhookAdminRestResource.RecipientsSettings(
                                List.of("admin@exemplo.gov.br\nBcc:outside@invalid.example"))));
        assertEquals(List.of("admin@exemplo.gov.br"),
                ClientWebhookRealmAlertConfigRepository.findRecipients(realm));
    }

    @Test
    void pathsAreReadOnlyGetAndWritePutForRecipientsOnly() throws Exception {
        assertEquals("recipients",
                ClientWebhookAdminRestResource.class
                        .getMethod("getRecipients").getAnnotation(Path.class).value());
        assertNotNull(ClientWebhookAdminRestResource.class.getMethod("getRecipients")
                .getAnnotation(GET.class));
        assertNotNull(ClientWebhookAdminRestResource.class
                .getMethod("updateRecipients", ClientWebhookAdminRestResource.RecipientsSettings.class)
                .getAnnotation(PUT.class));
        assertEquals("client-webhook-admin", ClientWebhookAdminRestProvider.ID);
    }

    @SuppressWarnings("unchecked")
    private static <T> T stub(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private static AdminPermissionEvaluator auth(boolean canRead, boolean canWrite) {
        RealmPermissionEvaluator realmPermission = stub(RealmPermissionEvaluator.class,
                (p, m, args) -> {
                    if ("requireViewRealm".equals(m.getName())) {
                        if (!canRead) throw new SecurityException("Missing realm read authorization");
                        return null;
                    }
                    if ("requireManageRealm".equals(m.getName())) {
                        if (!canWrite) throw new SecurityException("Missing realm write authorization");
                        return null;
                    }
                    throw new UnsupportedOperationException(m.getName());
                });
        return stub(AdminPermissionEvaluator.class,
                (p, m, args) -> {
                    if ("realm".equals(m.getName())) return realmPermission;
                    throw new UnsupportedOperationException(m.getName());
                });
    }

    private static RealmModel realm() {
        Map<String, String> attrs = new HashMap<>();
        return stub(RealmModel.class, (p, m, args) -> {
            if ("getAttribute".equals(m.getName())) return attrs.get(args[0]);
            if ("setAttribute".equals(m.getName())) {
                attrs.put((String) args[0], (String) args[1]);
                return null;
            }
            if ("removeAttribute".equals(m.getName())) {
                attrs.remove(args[0]);
                return null;
            }
            throw new UnsupportedOperationException(m.getName());
        });
    }
}
