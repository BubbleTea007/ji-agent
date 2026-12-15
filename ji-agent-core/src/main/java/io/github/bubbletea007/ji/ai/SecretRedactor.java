package io.github.bubbletea007.ji.ai;

import java.net.URI;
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
            "secret",
            "password",
            "passwd",
            "cookie",
            "credential",
            "private_key",
            "private-key");

    private static final Set<String> NON_SECRET_TOKEN_KEYS = Set.of(
            "max_tokens",
            "max_output_tokens",
            "max_completion_tokens",
            "max_input_tokens",
            "prompt_tokens",
            "completion_tokens",
            "total_tokens",
            "input_tokens",
            "output_tokens",
            "cached_tokens",
            "cache_read_input_tokens",
            "cache_creation_input_tokens",
            "reasoning_tokens",
            "thoughts_token_count",
            "prompt_token_count",
            "candidates_token_count",
            "total_token_count",
            "budget_tokens",
            "max_total_tokens",
            "default_max_tokens",
            "tokenizers_parallelism");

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
        if (lower.contains("token") && !isNonSecretTokenKey(lower)) {
            return true;
        }
        String upper = key.toUpperCase(Locale.ROOT);
        for (String prefix : SENSITIVE_ENV_PREFIXES) {
            if (upper.startsWith(prefix)) return true;
        }
        return false;
    }

    private static boolean isNonSecretTokenKey(String lower) {
        String normalized = lower.replace('-', '_');
        if (NON_SECRET_TOKEN_KEYS.contains(normalized)) return true;
        return normalized.endsWith("_tokens") || normalized.endsWith("tokens") || normalized.startsWith("tokenizer");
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

    /** Redacts embedded userinfo and sensitive query parameter values from a URL string. */
    public static String redactUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return rawUrl;
        try {
            URI uri = URI.create(rawUrl.trim());
            boolean hasUserInfo = uri.getRawUserInfo() != null;
            String rawQuery = uri.getRawQuery();
            String redactedQuery = redactQuery(rawQuery);
            if (!hasUserInfo && Objects.equals(rawQuery, redactedQuery)) return rawUrl;
            StringBuilder sb = new StringBuilder();
            if (uri.getScheme() != null) sb.append(uri.getScheme()).append("://");
            if (hasUserInfo) sb.append("***@");
            if (uri.getHost() != null) sb.append(uri.getHost());
            if (uri.getPort() >= 0) sb.append(':').append(uri.getPort());
            if (uri.getRawPath() != null) sb.append(uri.getRawPath());
            if (redactedQuery != null) sb.append('?').append(redactedQuery);
            if (uri.getRawFragment() != null) sb.append('#').append(uri.getRawFragment());
            return sb.toString();
        } catch (IllegalArgumentException e) {
            int at = rawUrl.indexOf('@');
            int scheme = rawUrl.indexOf("://");
            if (scheme >= 0 && at > scheme + 3) {
                return rawUrl.substring(0, scheme + 3) + "***" + rawUrl.substring(at);
            }
            return rawUrl;
        }
    }

    private static String redactQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) return rawQuery;
        String[] parts = rawQuery.split("&", -1);
        boolean changed = false;
        for (int i = 0; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            if (eq > 0) {
                String name = parts[i].substring(0, eq);
                if (isSensitiveKey(name)) {
                    parts[i] = name + "=***";
                    changed = true;
                }
            }
        }
        return changed ? String.join("&", parts) : rawQuery;
    }

    /**
     * Removes sensitive variables from {@code env} in place while preserving keys listed in
     * {@code allowlist} (matched case-insensitively).
     */
    public static void scrubEnvironment(Map<String, String> env, Collection<String> allowlist) {
        Objects.requireNonNull(env, "env");
        List<String> allowed = new ArrayList<>();
        if (allowlist != null) {
            for (String item : allowlist) {
                if (item != null && !item.isBlank()) allowed.add(item.trim().toLowerCase(Locale.ROOT));
            }
        }
        env.keySet().removeIf(key -> {
            if (key == null) return false;
            String lower = key.toLowerCase(Locale.ROOT);
            if (allowed.contains(lower)) return false;
            return isSensitiveKey(key);
        });
    }

    private static Object redactValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>(map.size());
            map.forEach((k, v) -> {
                String key = String.valueOf(k);
                copy.put(key, isSensitiveKey(key) ? "***" : redactValue(v));
            });
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) copy.add(redactValue(item));
            return Collections.unmodifiableList(copy);
        }
        return value;
    }
}
