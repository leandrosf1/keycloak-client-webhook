package com.leandrosf.keycloak.clientwebhook.runtime;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.Test;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SQL-shape / binding unit contract. This test intentionally does not claim
 * to execute Oracle SQL or prove real transaction/fencing behavior.
 */
class OracleClientWebhookOutboxTransientSqlTest {
    private static final OracleClientWebhookOutboxStore STORE =
            new OracleClientWebhookOutboxStore();

    @Test
    void http503RecordsFirstTransientFailureUnderExistingOwnershipFence() {
        Fixture fixture = new Fixture();
        assertTrue(STORE.markRetry(fixture.session, event(), "worker:claim", 503, 15,
                "RETRYABLE_HTTP_STATUS"));

        assertEquals(1, fixture.bindings.get("transient"));
        assertEquals(503, fixture.bindings.get("http"));
        assertEquals("RETRYABLE_HTTP_STATUS", fixture.bindings.get("reason"));
        assertEquals("worker:claim", fixture.bindings.get("owner"));
        assertEquals(2, fixture.bindings.get("attemptCount"));
        assertTrue(fixture.sql.get().contains(
                "TRANSIENT_FIRST_AT=CASE WHEN :transient=1 THEN "
                        + "COALESCE(TRANSIENT_FIRST_AT,SYSTIMESTAMP) ELSE TRANSIENT_FIRST_AT END"));
        assertTrue(fixture.sql.get().contains(
                ClientWebhookOutboxClaimFence.WHERE_CURRENT_CLAIM));
    }

    @Test
    void connectionExceptionRecordsTransientBut404DoesNot() {
        Fixture connection = new Fixture();
        assertTrue(STORE.markRetry(connection.session, event(), "worker:claim", null, 30,
                "DELIVERY_EXCEPTION"));
        assertEquals(1, connection.bindings.get("transient"));
        assertEquals(0, connection.bindings.get("http"));

        Fixture notFound = new Fixture();
        assertTrue(STORE.markRetry(notFound.session, event(), "worker:claim", 404, 300,
                "RETRYABLE_HTTP_404"));
        assertEquals(0, notFound.bindings.get("transient"));
    }

    @Test
    void terminalFailureDoesNotCreateTransientStartAndDeliveryDoesNotResetHistory() {
        Fixture terminal = new Fixture();
        assertTrue(STORE.markFailed(terminal.session, event(), "worker:claim", 401,
                "PERMANENT_HTTP_STATUS"));
        assertEquals(0, terminal.bindings.get("transient"));

        Fixture delivered = new Fixture();
        assertTrue(STORE.markDelivered(delivered.session, event(), "worker:claim", 204));
        assertFalse(delivered.sql.get().contains("TRANSIENT_FIRST_AT="),
                "Successful delivery must retain historical first transient failure");
    }

    private static ClientWebhookOutboxStore.ClaimedEvent event() {
        return new ClientWebhookOutboxStore.ClaimedEvent(
                "event-id", "realm-id", "realm", "client", "https://example.invalid/hook",
                5000, 3, 2, "{}", 3, 0, false);
    }

    @SuppressWarnings("unchecked")
    private static <T> T mock(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(),
                new Class<?>[]{type}, handler);
    }

    private static final class Fixture {
        final Map<String, Object> bindings = new HashMap<>();
        final AtomicReference<String> sql = new AtomicReference<>();
        final KeycloakSession session;

        Fixture() {
            Query query = mock(Query.class, (proxy, method, args) -> {
                if ("setParameter".equals(method.getName())) {
                    bindings.put((String) args[0], args[1]);
                    return proxy;
                }
                if ("executeUpdate".equals(method.getName())) return 1;
                throw new UnsupportedOperationException("Unexpected JPA Query method: "
                        + method.getName());
            });
            EntityManager em = mock(EntityManager.class, (proxy, method, args) -> {
                if ("createNativeQuery".equals(method.getName())) {
                    sql.set((String) args[0]);
                    return query;
                }
                throw new UnsupportedOperationException("Unexpected EntityManager method: "
                        + method.getName());
            });
            JpaConnectionProvider provider = mock(JpaConnectionProvider.class,
                    (proxy, method, args) -> {
                        if ("getEntityManager".equals(method.getName())) return em;
                        throw new UnsupportedOperationException(
                                "Unexpected JpaConnectionProvider method: " + method.getName());
                    });
            session = mock(KeycloakSession.class, (proxy, method, args) -> {
                if ("getProvider".equals(method.getName())
                        && args != null && args.length > 0
                        && args[0] == JpaConnectionProvider.class) {
                    return provider;
                }
                throw new UnsupportedOperationException("Unexpected KeycloakSession method: "
                        + method.getName());
            });
        }
    }
}
