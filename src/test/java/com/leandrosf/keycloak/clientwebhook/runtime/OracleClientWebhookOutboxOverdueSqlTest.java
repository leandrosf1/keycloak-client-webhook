package com.leandrosf.keycloak.clientwebhook.runtime;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.Test;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SQL-shape contract only. This does not claim to execute against Oracle 19c.
 */
class OracleClientWebhookOutboxOverdueSqlTest {

    @Test
    void onlyOverdueNonterminalEventsAreCountedAndNoPersonalDataIsRead() {
        AtomicReference<String> actualSql = new AtomicReference<>();
        KeycloakSession session = stubSession(actualSql, 3, 1);
        ClientWebhookOutboxStore.OverdueSnapshot counts =
                new OracleClientWebhookOutboxStore().summarizeOverdue(session);

        assertEquals(3, counts.overdue30Minutes());
        assertEquals(1, counts.overdue24Hours());
        String sql = actualSql.get();
        assertTrue(sql.startsWith("SELECT COUNT(*), "));
        assertTrue(sql.contains("STATUS IN ('PENDING','PROCESSING')"));
        assertTrue(sql.contains("TRANSIENT_FIRST_AT IS NOT NULL"));
        assertTrue(sql.contains("NUMTODSINTERVAL(30,'MINUTE')"));
        assertTrue(sql.contains("NUMTODSINTERVAL(24,'HOUR')"));
        assertFalse(sql.contains("PAYLOAD_JSON"));
        assertFalse(sql.contains("USER_ID"));
        assertFalse(sql.contains("CLIENT_ID"));
        assertFalse(sql.contains(" UPDATE "));
        assertFalse(sql.contains(" DELETE "));
    }

    @Test
    void emptyQueueHasZeroOverdueCounts() {
        KeycloakSession session = stubSession(new AtomicReference<String>(), 0, 0);
        ClientWebhookOutboxStore.OverdueSnapshot counts =
                new OracleClientWebhookOutboxStore().summarizeOverdue(session);
        assertEquals(0, counts.overdue30Minutes());
        assertEquals(0, counts.overdue24Hours());
    }

    @SuppressWarnings("unchecked")
    private static <T> T stub(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(),
                new Class<?>[]{type}, handler);
    }

    private static KeycloakSession stubSession(AtomicReference<String> sql, int thirty, int day) {
        Query q = stub(Query.class, (p, m, args) -> {
            if ("getSingleResult".equals(m.getName())) {
                return new Object[]{BigDecimal.valueOf(thirty), BigDecimal.valueOf(day)};
            }
            throw new UnsupportedOperationException(m.getName());
        });
        EntityManager em = stub(EntityManager.class, (p, m, args) -> {
            if ("createNativeQuery".equals(m.getName())) {
                sql.set((String) args[0]);
                return q;
            }
            throw new UnsupportedOperationException(m.getName());
        });
        JpaConnectionProvider provider = stub(JpaConnectionProvider.class, (p, m, args) -> {
            if ("getEntityManager".equals(m.getName())) return em;
            throw new UnsupportedOperationException(m.getName());
        });
        return stub(KeycloakSession.class, (p, m, args) -> {
            if ("getProvider".equals(m.getName()) && args[0] == JpaConnectionProvider.class) {
                return provider;
            }
            throw new UnsupportedOperationException(m.getName());
        });
    }
}
