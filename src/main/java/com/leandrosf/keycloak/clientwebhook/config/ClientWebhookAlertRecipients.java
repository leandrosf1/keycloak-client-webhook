package com.leandrosf.keycloak.clientwebhook.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Immutable transport-neutral validation/encoding contract for per-realm
 * operational-alert destinations. This does not send email or grant permissions.
 */
public final class ClientWebhookAlertRecipients {
    public static final int MAX_RECIPIENTS = 10;
    private static final Pattern EMAIL = Pattern.compile(
            "^[A-Za-z0-9.!#$%&'*+/=?^_{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+$");

    private ClientWebhookAlertRecipients() {}

    public static List<String> normalize(Collection<String> addresses) {
        if (addresses == null) throw new IllegalArgumentException("Recipient list required");
        if (addresses.size() > MAX_RECIPIENTS) {
            throw new IllegalArgumentException("Too many alert recipients");
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String raw : addresses) {
            if (raw == null || raw.indexOf('\r') >= 0 || raw.indexOf('\n') >= 0) {
                throw new IllegalArgumentException("Invalid alert recipient");
            }
            String email = raw.trim().toLowerCase(Locale.ROOT);
            if (!valid(email)) throw new IllegalArgumentException("Invalid alert recipient");
            normalized.add(email);
        }
        return List.copyOf(normalized);
    }

    private static boolean valid(String email) {
        if (email.length() > 254 || email.isEmpty() || email.contains("\r")
                || email.contains("\n") || !EMAIL.matcher(email).matches()) return false;
        int at = email.lastIndexOf('@');
        String local = email.substring(0, at);
        String domain = email.substring(at + 1);
        if (local.length() > 64 || local.startsWith(".") || local.endsWith(".")
                || local.contains("..") || domain.length() > 253) return false;
        for (String label : domain.split("\\.", -1)) {
            if (label.length() > 63 || label.isEmpty()
                    || label.startsWith("-") || label.endsWith("-")) return false;
        }
        return true;
    }

    /** Newline-separated storage is unambiguous because CR/LF in an address is forbidden. */
    public static String encode(Collection<String> addresses) {
        return String.join("\n", normalize(addresses));
    }

    /** Corrupt legacy content fails closed: do not silently drop a recipient. */
    public static List<String> decode(String stored) {
        if (stored == null || stored.isEmpty()) return List.of();
        String[] split = stored.split("\n", -1);
        List<String> addresses = new ArrayList<>();
        for (String part : split) {
            if (part.isEmpty()) throw new IllegalArgumentException("Invalid stored alert recipients");
            addresses.add(part);
        }
        return normalize(addresses);
    }
}
