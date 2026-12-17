package com.leandrosf.keycloak.clientwebhook.config;

import org.junit.jupiter.api.Test;
import org.keycloak.models.RealmModel;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ClientWebhookRealmAlertConfigTest {

    @Test
    void supportsMultipleRecipientsAndNormalizesDuplicates() {
        List<String> recipients = ClientWebhookAlertRecipients.normalize(Arrays.asList(
                "  Admin1@EXEMPLO.GOV.BR  ", "admin2@exemplo.gov.br",
                "admin1@exemplo.gov.br"));
        assertEquals(Arrays.asList("admin1@exemplo.gov.br",
                "admin2@exemplo.gov.br"), recipients);
        assertEquals(recipients,
                ClientWebhookAlertRecipients.decode(ClientWebhookAlertRecipients.encode(recipients)));
    }

    @Test
    void rejectsInjectionMalformedAddressesAndExcessiveRecipients() {
        for (String invalid : Arrays.asList(
                "admin@exemplo.gov.br\r\nBcc:alguem@fora.com",
                "admin@exemplo.gov.br\n",
                "sem-arroba", "admin@-exemplo.gov.br",
                "admin@exemplo..gov.br", ".admin@exemplo.gov.br",
                "admin..admin@exemplo.gov.br",
                "admin@exemplo.gov.br;evil@outro.gov.br")) {
            assertThrows(IllegalArgumentException.class,
                    () -> ClientWebhookAlertRecipients.normalize(Collections.singletonList(invalid)),
                    "must reject invalid recipient");
        }
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 11; i++) many.add("admin" + i + "@exemplo.gov.br");
        assertThrows(IllegalArgumentException.class,
                () -> ClientWebhookAlertRecipients.normalize(many));
        assertThrows(IllegalArgumentException.class,
                () -> ClientWebhookAlertRecipients.decode("admin@exemplo.gov.br\n"));
    }

    @Test
    void storageIsRealmScopedAndDoesNotReadMaster() {
        RealmModel portal = realm();
        RealmModel master = realm();
        ClientWebhookRealmAlertConfigRepository.saveRecipients(portal, Arrays.asList(
                "admin1@exemplo.gov.br", "admin2@exemplo.gov.br"));
        assertEquals(2, ClientWebhookRealmAlertConfigRepository.findRecipients(portal).size());
        assertEquals(Collections.emptyList(),
                ClientWebhookRealmAlertConfigRepository.findRecipients(master));
        assertThrows(UnsupportedOperationException.class,
                () -> ClientWebhookRealmAlertConfigRepository.findRecipients(portal).add("terceiro@exemplo.gov.br"));
        ClientWebhookRealmAlertConfigRepository.saveRecipients(portal, Collections.emptyList());
        assertEquals(Collections.emptyList(),
                ClientWebhookRealmAlertConfigRepository.findRecipients(portal));
    }

    @Test
    void invalidUpdateDoesNotChangeStoredConfiguration() {
        RealmModel realm = realm();
        ClientWebhookRealmAlertConfigRepository.saveRecipients(
                realm, Collections.singletonList("admin@exemplo.gov.br"));
        assertThrows(IllegalArgumentException.class,
                () -> ClientWebhookRealmAlertConfigRepository.saveRecipients(
                        realm, Collections.singletonList("invalido")));
        assertEquals(Collections.singletonList("admin@exemplo.gov.br"),
                ClientWebhookRealmAlertConfigRepository.findRecipients(realm));
    }

    @Test
    void corruptStorageFailsClosed() {
        RealmModel realm = realm();
        realm.setAttribute(ClientWebhookRealmAlertConfigRepository.RECIPIENTS_ATTRIBUTE,
                "admin@exemplo.gov.br\nnot-an-email");
        assertThrows(IllegalArgumentException.class,
                () -> ClientWebhookRealmAlertConfigRepository.findRecipients(realm));
    }

    private static RealmModel realm() {
        Map<String, String> attributes = new HashMap<>();
        return (RealmModel) Proxy.newProxyInstance(
                RealmModel.class.getClassLoader(),
                new Class<?>[]{RealmModel.class},
                (proxy, method, args) -> {
                    if ("getAttribute".equals(method.getName()) && args.length == 1) {
                        return attributes.get((String) args[0]);
                    }
                    if ("setAttribute".equals(method.getName()) && args.length == 2) {
                        attributes.put((String) args[0], (String) args[1]);
                        return null;
                    }
                    if ("removeAttribute".equals(method.getName())) {
                        attributes.remove((String) args[0]);
                        return null;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }
}
