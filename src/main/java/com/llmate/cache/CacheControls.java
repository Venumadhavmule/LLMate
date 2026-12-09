package com.llmate.cache;

import com.llmate.model.LlmChatRequest;

import java.time.Duration;
import java.util.Map;

/**
 * Per-request cache controls from {@code providerOptions.cache} (LiteLLM {@code cache={...}}):
 * {@code no-cache} (skip the read), {@code no-store} (skip the write), {@code ttl} seconds,
 * {@code s-maxage} seconds (accept only entries younger than that), {@code namespace}, {@code use} (opt in with mode=default-off).
 * Keys accept {@code -}, {@code _} or camelCase spellings.
 */
public record CacheControls(boolean noCache, boolean noStore, Duration ttl, Duration sMaxAge, String namespace,
        Boolean use) {

    public static final CacheControls NONE = new CacheControls(false, false, null, null, null, null);

    public static CacheControls of(LlmChatRequest r) {
        if (r == null || r.getProviderOptions() == null || !(r.getProviderOptions().get("cache") instanceof Map<?, ?> m)) {
            return NONE;
        }
        return new CacheControls(bool(m, "no-cache", "no_cache", "noCache") == Boolean.TRUE,
                bool(m, "no-store", "no_store", "noStore") == Boolean.TRUE,
                seconds(m, "ttl"), seconds(m, "s-maxage", "s_maxage", "sMaxAge"),
                str(m, "namespace"), bool(m, "use"));
    }

    private static Object get(Map<?, ?> m, String... keys) {
        for (String k : keys) {
            if (m.get(k) != null) {
                return m.get(k);
            }
        }
        return null;
    }

    private static Boolean bool(Map<?, ?> m, String... keys) {
        Object v = get(m, keys);
        return v == null ? null : Boolean.valueOf(v.toString());
    }

    private static String str(Map<?, ?> m, String... keys) {
        Object v = get(m, keys);
        return v == null || v.toString().isBlank() ? null : v.toString();
    }

    private static Duration seconds(Map<?, ?> m, String... keys) {
        Object v = get(m, keys);
        if (v == null) {
            return null;
        }
        try {
            double s = v instanceof Number n ? n.doubleValue() : Double.parseDouble(v.toString().trim());
            return s > 0 ? Duration.ofMillis((long) (s * 1000)) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
