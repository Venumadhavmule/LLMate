package com.llmate.routing;

import com.llmate.model.LlmChatRequest;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Client headers forwarded to the provider for some model groups (LiteLLM
 * {@code forward_client_headers_to_llm_api}). The controller stores the forwardable headers under
 * {@link #OPTION}; the gateway moves them into {@code providerOptions.http_headers} only for the targets whose
 * group is listed in {@code llmate.routing.forward-client-headers}.
 */
public final class ClientHeaders {

    /** providerOptions key carrying the forwardable client headers until a target is chosen. */
    public static final String OPTION = "client_headers";

    private ClientHeaders() { }

    /** Keeps the headers a group may forward: {@code x-*} except {@code x-stainless*} and {@code x-llmate-*}, and {@code anthropic-beta}. Names lower case. */
    public static Map<String, String> forwardable(Map<String, String> headers) {
        Map<String, String> out = new LinkedHashMap<>();
        if (headers == null) {
            return out;
        }
        headers.forEach((name, value) -> {
            if (name == null || value == null) {
                return;
            }
            String n = name.trim().toLowerCase(Locale.ROOT);
            boolean xHeader = n.startsWith("x-") && !n.startsWith("x-stainless") && !n.startsWith("x-llmate-");
            if (xHeader || "anthropic-beta".equals(n)) {
                out.put(n, value);
            }
        });
        return out;
    }

    /**
     * The request without {@link #OPTION}, with the forwardable headers added to {@code http_headers} when the
     * target's group is in {@code groups} (case insensitive). The request itself is not modified.
     */
    public static LlmChatRequest applyTo(LlmChatRequest routed, ProviderResolution target, List<String> groups) {
        if (routed.getProviderOptions() == null || !routed.getProviderOptions().containsKey(OPTION)) {
            return routed;
        }
        Map<String, Object> o = new HashMap<>(routed.getProviderOptions());
        Object raw = o.remove(OPTION);
        if (target.group() != null && groups != null && groups.stream()
                .anyMatch(g -> g != null && g.trim().equalsIgnoreCase(target.group()))
                && raw instanceof Map<?, ?> m && !m.isEmpty()) {
            Map<String, String> h = new HashMap<>();
            if (o.get("http_headers") instanceof Map<?, ?> existing) {
                existing.forEach((k, v) -> h.put(String.valueOf(k), String.valueOf(v)));
            }
            m.forEach((k, v) -> h.putIfAbsent(String.valueOf(k), String.valueOf(v)));
            o.put("http_headers", h);
        }
        routed.setProviderOptions(o);
        return routed;
    }
}
