package com.llmate.cache;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** SHA-256 cache key of a chat request (LiteLLM builds it from the call params, excluding metadata). */
public final class CacheKeys {

    /** providerOptions that do not change the model output: never part of the key. */
    private static final Set<String> NON_SEMANTIC = Set.of("cache", "include_routing", "timeout", "stream_timeout",
            "stream_idle_timeout", "num_retries", "tags", "session_id", "priority");

    private CacheKeys() { }

    /** Key of one embedding input (per-element cache). */
    public static String embeddingKey(String provider, String model, String input, String namespace) {
        return sha256("emb\nns=" + (namespace == null ? "" : namespace) + "\nprovider=" + provider + "\nmodel=" + model
                + "\ninput=" + input);
    }

    public static String chatKey(LlmChatRequest r, String namespace) {
        StringBuilder sb = new StringBuilder();
        sb.append("ns=").append(namespace == null ? "" : namespace).append('\n');
        sb.append("provider=").append(r.getProvider()).append('\n');
        sb.append("model=").append(r.getModel()).append('\n');
        sb.append("temperature=").append(r.getTemperature()).append('\n');
        sb.append("maxTokens=").append(r.getMaxTokens()).append('\n');
        for (LlmMessage m : r.getMessages()) {
            sb.append("msg=").append(m.getRole()).append(':').append(m.getContent() == null ? "" : m.getContent().length())
                    .append(':').append(m.getContent()).append('\n');
        }
        if (r.getProviderOptions() != null) {
            Map<String, Object> sorted = new TreeMap<>(r.getProviderOptions());
            sorted.forEach((k, v) -> {
                if (!NON_SEMANTIC.contains(k)) {
                    sb.append("opt=").append(k).append('=').append(v).append('\n');
                }
            });
        }
        return sha256(sb.toString());
    }

    private static String sha256(String text) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
