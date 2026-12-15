package io.github.bubbletea007.ji.ai;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Central best-effort secret redaction and environment scrubbing utilities shared by model
 * clients, MCP connection diagnostics, command execution, and Spring configuration rendering.
 *
 * <p>This is a hygiene helper, never an isolation or security boundary.
 */
public final class SecretRedactor {
    private static final List<String> SENSITIVE_KEY_SUBSTRINGS = List.of(
            "authorization",
            "api_key",
            "api-key",
            "apikey",
            "token",
            "secret",
            "password",
            "passwd",
            "cookie",
            "credential",
            "private_key",
            "private-key");

    private static final Set<String> SENSITIVE_ENV_PREFIXES =
            Set.of("OPENAI_", "ANTHROPIC_", "GEMINI_", "GOOGLE_API_", "AWS_", "AZURE_", "GCP_");

    private SecretRedactor() {}

    /** Returns whether a map key or header name may carry a secret value. */
    public static boolean isSensitiveKey(String key) {
        if (key == null) return false;
        String lower = key.toLowerCase(Locale.ROOT);
        for (String needle : SENSITIVE_KEY_SUBSTRINGS) {
            if (lower.contains(needle)) return true;
        }
        String upper = key.toUpperCase(Locale.ROOT);
        for (String prefix : SENSITIVE_ENV_PREFIXES) {
            if (upper.startsWith(prefix)) return true;
        }
        return false;
    }

    /** Returns an unmodifiable copy with sensitive values replaced by {@code ***}. */
    public static Map<String, String> redactStringMap(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) return Map.of();
        Map<String, String> out = new LinkedHashMap<>(raw.size());
        raw.forEach((k, v) -> out.put(k, isSensitiveKey(k) ? "***" : v));
        return Collections.unmodifiableMap(out);
    }

    /** Returns an unmodifiable deep copy with sensitive values replaced by {@code ***}. */
    public static Map<String, Object> redactObjectMap(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>(raw.size());
        raw.forEach((k, v) -> out.put(k, isSensitiveKey(k) ? "***" : redactValue(v)));
        return Collections.unmodifiableMap(out);
    }

    /** Recursively redacts maps and lists while leaving scalar values unchanged. */
    public static Object redactValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> nested = new LinkedHashMap<>();
            map.forEach((k, v) -> {
                String key = String.valueOf(k);
                nested.put(key, isSensitiveKey(key) ? "***" : redactValue(v));
            });
            return Collections.unmodifiableMap(nested);
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) out.add(redactValue(item));
            return Collections.unmodifiableList(out);
        }
        return value;
    }

    /**
     * Removes sensitive environment variables in place unless explicitly allowed. Matching is
     * case-insensitive for both variable names and allowlist entries.
     */
    public static void scrubEnvironment(Map<String, String> env, Collection<String> allowlist) {
        Objects.requireNonNull(env, "env");
        Set<String> allowedUpper = new java.util.HashSet<>();
        if (allowlist != null) {
            for (String allowed : allowlist) {
                if (allowed != null) allowedUpper.add(allowed.toUpperCase(Locale.ROOT));
            }
        }
        env.keySet().removeIf(name -> {
            if (name == null) return false;
            String upper = name.toUpperCase(Locale.ROOT);
            if (allowedUpper.contains(upper)) return false;
            return isSensitiveKey(name);
        });
    }
}
