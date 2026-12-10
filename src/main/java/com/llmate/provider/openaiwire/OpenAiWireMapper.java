package com.llmate.provider.openaiwire;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmChatResponse;
import com.llmate.model.LlmChoice;
import com.llmate.model.LlmEmbeddingRequest;
import com.llmate.model.LlmEmbeddingResponse;
import com.llmate.model.LlmMessage;
import com.llmate.model.LlmStreamChunk;
import com.llmate.model.LlmToolCall;
import com.llmate.model.LlmUsage;
import com.llmate.provider.StreamUsage;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Maps LLMate's internal chat and embedding models to and from the OpenAI wire format (JSON bodies, as the
 * {@code /v1/chat/completions} and {@code /v1/embeddings} endpoints define them). Pure functions over
 * {@code Map<String,Object>}, so they can be unit-tested without HTTP.
 *
 * <p>Mapped mode (slice A of the openai-passthrough plan): the request is rebuilt from the internal model, so fields
 * the internal model does not carry are dropped. Audio parts are not sent yet (no {@code input_audio} mapping).
 */
public final class OpenAiWireMapper {

    /** Fields of {@code providerOptions} copied verbatim into the request body (OpenAI sampling and behaviour fields). */
    static final List<String> PASSTHROUGH_OPTIONS = List.of("frequency_penalty", "presence_penalty", "logit_bias",
            "logprobs", "top_logprobs", "parallel_tool_calls", "service_tier", "verbosity", "prompt_cache_key", "n");

    static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private OpenAiWireMapper() {
    }

    // ── chat request ─────────────────────────────────────────────────

    public static Map<String, Object> chatBody(LlmChatRequest req, boolean stream) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("model", req.getModel());
        List<Object> messages = new ArrayList<>();
        for (LlmMessage m : req.getMessages()) {
            messages.add(message(m));
        }
        b.put("messages", messages);
        if (req.getTemperature() != null) {
            b.put("temperature", req.getTemperature());
        }
        if (req.getMaxTokens() != null) {
            b.put("max_tokens", req.getMaxTokens());
        }
        if (req.getTopP() != null) {
            b.put("top_p", req.getTopP());
        }
        if (req.getStop() != null && !req.getStop().isEmpty()) {
            b.put("stop", req.getStop());
        }
        if (req.getSeed() != null) {
            b.put("seed", req.getSeed());
        }
        if (req.getUser() != null) {
            b.put("user", req.getUser());
        }
        if (req.getReasoningEffort() != null) {
            b.put("reasoning_effort", req.getReasoningEffort());
        }
        Map<String, Object> format = responseFormat(req);
        if (format != null) {
            b.put("response_format", format);
        }
        if (req.getTools() != null && !req.getTools().isEmpty()) {
            b.put("tools", req.getTools());
            if (req.getToolChoice() != null) {
                b.put("tool_choice", req.getToolChoice());
            }
        }
        Map<String, Object> o = req.getProviderOptions();
        if (o != null) {
            for (String k : PASSTHROUGH_OPTIONS) {
                if (o.get(k) != null) {
                    b.put(k, o.get(k));
                }
            }
        }
        if (stream) {
            b.put("stream", true);
            if (!StreamUsage.disabled(req)) {
                b.put("stream_options", Map.of("include_usage", true));
            }
        }
        return b;
    }

    /**
     * The caller's body for a wire deployment (raw mode): everything the caller sent goes through, except the
     * rewrites of the plan: {@code model} is the deployment's, {@code x_llmate} is removed, {@code messages} are
     * re-serialized only when a filter changed them, a stream always asks for the usage frame.
     */
    public static Map<String, Object> rawChatBody(LlmChatRequest req, boolean stream) {
        Map<String, Object> b = new LinkedHashMap<>(req.getWireBody());
        b.put("model", req.getModel());
        b.remove("x_llmate");
        if (!String.valueOf(req.getMessages()).equals(req.getWireMessagesSnapshot())) {
            b.put("messages", chatBody(req, stream).get("messages"));
        }
        if (stream) {
            Map<String, Object> so = new LinkedHashMap<>(map(b.get("stream_options")));
            so.put("include_usage", true);
            b.put("stream_options", so);
            b.put("stream", true);
        }
        return b;
    }

    static Map<String, Object> message(LlmMessage m) {
        Map<String, Object> out = new LinkedHashMap<>();
        String text = m.getContent() == null ? "" : m.getContent();
        switch (m.getRole()) {
            case SYSTEM -> {
                out.put("role", "system");
                out.put("content", text);
            }
            case ASSISTANT -> {
                out.put("role", "assistant");
                boolean calls = m.hasToolCalls();
                out.put("content", calls && text.isEmpty() ? null : text);
                if (calls) {
                    List<Object> tc = new ArrayList<>();
                    for (LlmToolCall c : m.getToolCalls()) {
                        tc.add(Map.of("id", c.id(), "type", "function",
                                "function", Map.of("name", c.name(), "arguments", c.arguments() == null ? "{}" : c.arguments())));
                    }
                    out.put("tool_calls", tc);
                }
            }
            case TOOL -> {
                out.put("role", "tool");
                out.put("content", text);
                out.put("tool_call_id", m.getToolCallId());
            }
            default -> {
                out.put("role", "user");
                if (m.hasImages() || m.hasFiles()) {
                    List<Object> parts = new ArrayList<>();
                    parts.add(Map.of("type", "text", "text", text));
                    for (String url : m.hasImages() ? m.getImages() : List.<String>of()) {
                        parts.add(Map.of("type", "image_url", "image_url", Map.of("url", url)));
                    }
                    for (Map<String, Object> f : m.hasFiles() ? m.getFiles() : List.<Map<String, Object>>of()) {
                        parts.add(Map.of("type", "file", "file", f));
                    }
                    out.put("content", parts);
                } else {
                    out.put("content", text);
                }
            }
        }
        return out;
    }

    static Map<String, Object> responseFormat(LlmChatRequest req) {
        if ("json_object".equals(req.getResponseFormat())) {
            return Map.of("type", "json_object");
        }
        if ("json_schema".equals(req.getResponseFormat()) && req.getResponseSchema() != null) {
            try {
                Map<String, Object> schema = JSON.readValue(req.getResponseSchema(), new TypeReference<>() { });
                return Map.of("type", "json_schema", "json_schema", Map.of("name", "response", "schema", schema));
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("responseSchema is not a JSON object: " + e.getOriginalMessage(), e);
            }
        }
        return null;
    }

    // ── chat response ────────────────────────────────────────────────

    /** A non-streamed {@code chat.completion} body as an internal response (one choice per returned generation). */
    public static LlmChatResponse chatResponse(Map<String, Object> json, String providerId, String requestedModel) {
        List<LlmChoice> choices = new ArrayList<>();
        int i = 0;
        for (Object c : list(json.get("choices"))) {
            Map<String, Object> choice = map(c);
            Map<String, Object> msg = map(choice.get("message"));
            String content = str(msg.get("content"));
            LlmMessage m = LlmMessage.assistant(content == null ? "" : content);
            List<LlmToolCall> calls = toolCalls(list(msg.get("tool_calls")));
            if (!calls.isEmpty()) {
                m.setToolCalls(calls);
            }
            if (msg.get("refusal") instanceof String r) {
                m.setRefusal(r);
            }
            String finish = str(choice.get("finish_reason"));
            choices.add(new LlmChoice(i++, m, finish == null ? "stop" : finish));
        }
        String model = json.get("model") instanceof String s ? s : requestedModel;
        String id = json.get("id") instanceof String s ? s : UUID.randomUUID().toString();
        return new LlmChatResponse(id, providerId, model, choices, usage(map(json.get("usage"))), Instant.now());
    }

    /** One {@code chat.completion.chunk} event. Usage-only events (no choices) carry just the usage. */
    public static LlmStreamChunk streamChunk(Map<String, Object> json, String providerId, String requestedModel,
            String streamId) {
        Map<String, Object> choice = list(json.get("choices")).isEmpty() ? Map.of() : map(list(json.get("choices")).get(0));
        Map<String, Object> delta = map(choice.get("delta"));
        String finish = str(choice.get("finish_reason"));
        String model = json.get("model") instanceof String s ? s : requestedModel;
        String id = json.get("id") instanceof String s ? s : streamId;
        LlmUsage usage = json.get("usage") == null ? null : usage(map(json.get("usage")));
        return LlmStreamChunk.builder()
                .id(id)
                .provider(providerId)
                .model(model)
                .deltaContent(delta.get("content") instanceof String s ? s : "")
                .finished(finish != null)
                .finishReason(finish == null ? null : finish.toLowerCase(java.util.Locale.ROOT))
                .usage(usage)
                .toolCalls(toolCalls(list(delta.get("tool_calls"))))
                .build();
    }

    // ── embeddings ───────────────────────────────────────────────────

    /** The caller's embeddings body with {@code model} replaced by the deployment model and {@code x_llmate} removed. */
    public static Map<String, Object> rawEmbeddingBody(LlmEmbeddingRequest req) {
        Map<String, Object> b = new LinkedHashMap<>(req.getWireBody());
        b.put("model", req.getModel());
        b.remove("x_llmate");
        return b;
    }

    public static Map<String, Object> embeddingBody(LlmEmbeddingRequest req) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("model", req.getModel());
        b.put("input", req.getInputs());
        b.put("encoding_format", "float");
        if (req.getDimensions() != null) {
            b.put("dimensions", req.getDimensions());
        }
        if (req.getUser() != null) {
            b.put("user", req.getUser());
        }
        return b;
    }

    public static LlmEmbeddingResponse embeddingResponse(Map<String, Object> json, String providerId, String requestedModel) {
        List<float[]> vectors = new ArrayList<>();
        for (Object d : list(json.get("data"))) {
            List<Object> v = list(map(d).get("embedding"));
            float[] f = new float[v.size()];
            for (int i = 0; i < f.length; i++) {
                f[i] = ((Number) v.get(i)).floatValue();
            }
            vectors.add(f);
        }
        String model = json.get("model") instanceof String s ? s : requestedModel;
        Map<String, Object> u = map(json.get("usage"));
        return new LlmEmbeddingResponse(providerId, model, vectors, LlmUsage.of(intOf(u.get("prompt_tokens")), 0));
    }

    // ── helpers ──────────────────────────────────────────────────────

    static LlmUsage usage(Map<String, Object> u) {
        if (u.isEmpty()) {
            return LlmUsage.empty();
        }
        int p = intOf(u.get("prompt_tokens"));
        int c = intOf(u.get("completion_tokens"));
        int total = u.get("total_tokens") == null ? p + c : intOf(u.get("total_tokens"));
        int cached = intOf(map(u.get("prompt_tokens_details")).get("cached_tokens"));
        int reasoning = intOf(map(u.get("completion_tokens_details")).get("reasoning_tokens"));
        LlmUsage out = new LlmUsage(p, c, total, cached, 0);
        out.setReasoningTokens(reasoning);
        return out;
    }

    static List<LlmToolCall> toolCalls(List<Object> raw) {
        List<LlmToolCall> out = new ArrayList<>();
        for (Object o : raw) {
            Map<String, Object> tc = map(o);
            Map<String, Object> fn = map(tc.get("function"));
            out.add(new LlmToolCall(str(tc.get("id")), str(fn.get("name")), str(fn.get("arguments"))));
        }
        return out;
    }

    static int intOf(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    static String str(Object o) {
        return o instanceof String s ? s : null;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object o) {
        return o instanceof List<?> l ? (List<Object>) l : List.of();
    }
}
