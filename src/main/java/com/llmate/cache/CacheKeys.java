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
            "stream_idle_timeout", "num_retries", "tags", "session_id", "priority", "http_headers", "client_headers");

    private CacheKeys() { }

    /** Key of one embedding input (per-element cache). */
    public static String embeddingKey(String provider, String model, String input, String namespace) {
        return embeddingKey(provider, model, input, namespace, null);
    }

    /** As above; {@code dimensions} changes the vector, so it is part of the key when set. */
    public static String embeddingKey(String provider, String model, String input, String namespace, Integer dimensions) {
        return sha256("emb\nns=" + (namespace == null ? "" : namespace) + "\nprovider=" + provider + "\nmodel=" + model
                + (dimensions == null ? "" : "\ndimensions=" + dimensions) + "\ninput=" + input);
    }

    /** Key of one moderation call. */
    public static String moderationKey(String provider, String model, String input, String namespace) {
        return sha256("mod\nns=" + (namespace == null ? "" : namespace) + "\nprovider=" + provider + "\nmodel=" + model
                + "\ninput=" + input);
    }

    /** Key of an image or speech call: kind, provider, model, then every parameter in order (options sorted). */
    public static String mediaKey(String kind, String provider, String model, String namespace, Object... parts) {
        StringBuilder sb = new StringBuilder(kind).append("\nns=").append(namespace == null ? "" : namespace)
                .append("\nprovider=").append(provider).append("\nmodel=").append(model);
        for (Object part : parts) {
            sb.append('\n').append(part instanceof Map<?, ?> m ? new TreeMap<>(m).toString() : String.valueOf(part));
        }
        return sha256(sb.toString());
    }

    public static String chatKey(LlmChatRequest r, String namespace) {
        return chatKey(r, namespace, true);
    }

    /**
     * Scope of the semantic cache: the key of everything except the message texts (model, parameters, tools, options), so
     * only requests that are equal but for the prompt can match each other.
     */
    public static String chatScope(LlmChatRequest r, String namespace) {
        return chatKey(r, namespace, false);
    }

    /** The text that is embedded for the semantic cache: every message, {@code role: content}, in order. */
    public static String promptText(LlmChatRequest r) {
        StringBuilder sb = new StringBuilder();
        for (LlmMessage m : r.getMessages()) {
            if (m.getContent() != null && !m.getContent().isBlank()) {
                sb.append(m.getRole()).append(": ").append(m.getContent()).append('\n');
            }
        }
        return sb.toString().strip();
    }

    private static String chatKey(LlmChatRequest r, String namespace, boolean withMessages) {
        StringBuilder sb = new StringBuilder();
        sb.append("ns=").append(namespace == null ? "" : namespace).append('\n');
        sb.append("provider=").append(r.getProvider()).append('\n');
        sb.append("model=").append(r.getModel()).append('\n');
        sb.append("temperature=").append(r.getTemperature()).append('\n');
        sb.append("maxTokens=").append(r.getMaxTokens()).append('\n');
        sb.append("topP=").append(r.getTopP()).append("\nstop=").append(r.getStop()).append("\nseed=").append(r.getSeed())
                .append("\nuser=").append(r.getUser()).append("\nrf=").append(r.getResponseFormat())
                .append(r.getResponseSchema()).append("\nre=").append(r.getReasoningEffort())
                .append("\ntools=").append(r.getTools()).append("\ntc=").append(r.getToolChoice()).append('\n');
        for (LlmMessage m : withMessages ? r.getMessages() : java.util.List.<LlmMessage>of()) {
            sb.append("msg=").append(m.getRole()).append(':').append(m.getContent() == null ? "" : m.getContent().length())
                    .append(':').append(m.getContent()).append("|calls=").append(m.getToolCalls())
                    .append("|id=").append(m.getToolCallId()).append("|img=").append(m.getImages()).append("|aud=").append(m.getAudio()).append("|vid=").append(m.getVideo()).append("|file=").append(m.getFiles()).append('\n');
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
