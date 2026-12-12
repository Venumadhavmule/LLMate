package com.llmate.openai;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmate.routing.ContextWindowCheck;
import com.llmate.config.LlmateProperties;
import com.llmate.dto.ChatMessageDto;
import com.llmate.exception.LlmErrorCode;
import com.llmate.exception.LlmException;
import com.llmate.gateway.LlmGateway;
import com.llmate.model.*;
import com.llmate.routing.ClientHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;

/**
 * OpenAI-compatible surface under {@code /v1}: chat completions (blocking and SSE), embeddings and models, in the
 * OpenAI wire format (snake_case, {@code object} fields, OpenAI error body, {@code [DONE]} terminator), so an
 * unmodified OpenAI SDK works with {@code base_url=http://host:8080/v1}. The native API stays under {@code /api/v1}.
 * The {@code Authorization} header is accepted and ignored (no auth, decision D3).
 */
@RestController
@RequestMapping("/v1")
public class OpenAiController {

    /** A 400 in OpenAI shape naming the offending parameter. */
    public static final class OpenAiBadRequest extends RuntimeException {
        private final String param;
        private final String code;

        public OpenAiBadRequest(String message, String param, String code) {
            super(message);
            this.param = param;
            this.code = code;
        }

        public String param() {
            return param;
        }

        public String code() {
            return code;
        }
    }

    /** A 404 in OpenAI shape for a missing stored resource. */
    public static final class OpenAiNotFound extends RuntimeException {
        private final String param;

        public OpenAiNotFound(String message, String param) {
            super(message);
            this.param = param;
        }

        public String param() {
            return param;
        }
    }

    private static final java.util.regex.Pattern EMPTY_CHOICES = java.util.regex.Pattern.compile("\"choices\"\\s*:\\s*\\[\\s*\\]");

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final LlmGateway gateway;
    private final LlmateProperties props;
    /** {@code created} of every model: LiteLLM's constant {@code DEFAULT_MODEL_CREATED_AT_TIME} (a stable value, not the startup time). */
    static final long MODEL_CREATED = 1677610602L;

    public OpenAiController(LlmGateway gateway, LlmateProperties props) {
        this.gateway = gateway;
        this.props = props;
    }

    // ── chat completions ─────────────────────────────────────────────

    @PostMapping("/chat/completions")
    public Mono<ResponseEntity<Object>> chatCompletions(@RequestBody Map<String, Object> body,
            @RequestHeader Map<String, String> headers) {
        LlmChatRequest req = toChatRequest(body, headers);
        // raw mode: a wire deployment forwards the caller's body as is; the others ignore it
        req.setWireBody(new LinkedHashMap<>(body));
        req.setWireMessagesSnapshot(String.valueOf(req.getMessages()));
        boolean stream = Boolean.TRUE.equals(body.get("stream"));
        if (!stream) {
            return Mono.fromCallable(() -> {
                LlmChatResponse r = gateway.chat(req);
                return withRateLimit(ResponseEntity.ok(), gateway, r.getServedBy()).contentType(MediaType.APPLICATION_JSON)
                        .<Object>body(r.getWireBody() != null ? r.getWireBody() : chatResponse(r));
            }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
        }
        boolean includeUsage = body.get("stream_options") instanceof Map<?, ?> so && Boolean.TRUE.equals(so.get("include_usage"));
        return gateway.chatStreamPlanAsync(req).map(plan -> withRateLimit(ResponseEntity.ok(), gateway, plan.primary())
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .header("x-llmate-primary", plan.primary())
                .<Object>body(sse(plan.flux(), req.getModel(), includeUsage)));
    }

    /**
     * OpenAI {@code x-ratelimit-*} headers of the deployment behind {@code servedBy}: limit and remaining requests and
     * tokens per minute, only for the caps that are configured. The reset is the minute window length (a rolling window).
     */
    static Map<String, String> rateLimitHeaders(com.llmate.routing.DeploymentRegistry reg, String servedBy) {
        Map<String, String> h = new LinkedHashMap<>();
        reg.deploymentOfServedBy(servedBy).ifPresent(d -> {
            long[] rem = reg.remaining(d);
            if (d.rpm() > 0) {
                h.put("x-ratelimit-limit-requests", String.valueOf(d.rpm()));
                h.put("x-ratelimit-remaining-requests", String.valueOf(rem[com.llmate.routing.DeploymentRegistry.REMAINING_REQUESTS]));
                h.put("x-ratelimit-reset-requests", "60s");
            }
            if (d.tpm() > 0) {
                h.put("x-ratelimit-limit-tokens", String.valueOf(d.tpm()));
                h.put("x-ratelimit-remaining-tokens", String.valueOf(rem[com.llmate.routing.DeploymentRegistry.REMAINING_TOKENS]));
                h.put("x-ratelimit-reset-tokens", "60s");
            }
        });
        return h;
    }

    /** The rate-limit headers of {@code servedBy} added to a response under construction. */
    static ResponseEntity.BodyBuilder withRateLimit(ResponseEntity.BodyBuilder b, LlmGateway gateway, String servedBy) {
        rateLimitHeaders(gateway.router().deployments(), servedBy).forEach(b::header);
        return b;
    }

    /** Chunks as {@code chat.completion.chunk} events, then the optional usage chunk, then {@code [DONE]}. */
    static Flux<ServerSentEvent<String>> sse(Flux<LlmStreamChunk> chunks, String requestedModel, boolean includeUsage) {
        long created = System.currentTimeMillis() / 1000;
        String[] id = {null};
        String[] model = {requestedModel};
        boolean[] first = {true};
        boolean[] sawTools = {false};
        int[] toolIndex = {0};
        LlmUsage[] usage = {null};
        boolean[] rawUsage = {false};
        Flux<ServerSentEvent<String>> events = chunks.concatMap(c -> {
            if (c.getWireData() != null) {
                // raw frame of a wire deployment: verbatim, except the usage-only frame the caller did not ask for
                boolean usageOnly = c.getUsage() != null && EMPTY_CHOICES.matcher(c.getWireData()).find();
                if (usageOnly && !includeUsage) {
                    return Flux.empty();
                }
                rawUsage[0] |= usageOnly;
                return Flux.just(ServerSentEvent.<String>builder(c.getWireData()).build());
            }
            if (c.getId() != null && id[0] == null) {
                id[0] = c.getId();
            }
            if (c.getModel() != null) {
                model[0] = c.getModel();
            }
            List<Map<String, Object>> out = new ArrayList<>();
            Map<String, Object> delta = new LinkedHashMap<>();
            if (first[0]) {
                delta.put("role", "assistant");
                first[0] = false;
            }
            if (c.getDeltaContent() != null && !c.getDeltaContent().isEmpty()) {
                delta.put("content", c.getDeltaContent());
            }
            if (c.getToolCalls() != null && !c.getToolCalls().isEmpty()) {
                sawTools[0] = true;
                List<Map<String, Object>> tcs = new ArrayList<>();
                for (LlmToolCall t : c.getToolCalls()) {
                    Map<String, Object> fn = new LinkedHashMap<>();
                    fn.put("name", t.name());
                    fn.put("arguments", t.arguments());
                    Map<String, Object> tc = new LinkedHashMap<>();
                    tc.put("index", toolIndex[0]++);
                    tc.put("id", t.id());
                    tc.put("type", "function");
                    tc.put("function", fn);
                    tcs.add(tc);
                }
                delta.put("tool_calls", tcs);
            }
            if (c.isFinished()) {
                usage[0] = c.getUsage();
            }
            if (!delta.isEmpty() || c.isFinished()) {
                String finish = c.isFinished()
                        ? (sawTools[0] ? "tool_calls" : finishReason(c.getFinishReason(), false)) : null;
                out.add(chunk(id[0], created, model[0], delta, finish, null));
            }
            return Flux.fromIterable(out).map(OpenAiController::event);
        });
        Flux<ServerSentEvent<String>> tail = Flux.defer(() -> {
            List<ServerSentEvent<String>> t = new ArrayList<>();
            if (includeUsage && usage[0] != null && !rawUsage[0]) {
                Map<String, Object> m = chunk(id[0], created, model[0], null, null, usage(usage[0]));
                m.put("choices", List.of());
                t.add(event(m));
            }
            t.add(ServerSentEvent.<String>builder("[DONE]").build());
            return Flux.fromIterable(t);
        });
        return events.concatWith(tail).onErrorResume(e -> {
            LlmErrorCode c = e instanceof LlmException le ? le.getErrorCode() : LlmErrorCode.LLM_INTERNAL_ERROR;
            return Flux.just(event(OpenAiErrors.body(e.getMessage(), OpenAiErrors.typeOf(c), null, OpenAiErrors.codeOf(c))));
        });
    }

    private static Map<String, Object> chunk(String id, long created, String model, Map<String, Object> delta,
            String finish, Map<String, Object> usage) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id == null ? "chatcmpl-" + UUID.randomUUID() : id);
        m.put("object", "chat.completion.chunk");
        m.put("created", created);
        m.put("model", model);
        Map<String, Object> ch = new LinkedHashMap<>();
        ch.put("index", 0);
        ch.put("delta", delta == null ? Map.of() : delta);
        ch.put("finish_reason", finish);
        m.put("choices", List.of(ch));
        if (usage != null) {
            m.put("usage", usage);
        }
        return m;
    }

    private static ServerSentEvent<String> event(Object o) {
        try {
            return ServerSentEvent.<String>builder(MAPPER.writeValueAsString(o)).build();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static Map<String, Object> chatResponse(LlmChatResponse r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId() != null && r.getId().startsWith("chatcmpl-") ? r.getId() : "chatcmpl-" + (r.getId() == null ? UUID.randomUUID() : r.getId()));
        m.put("object", "chat.completion");
        m.put("created", r.getCreatedAt() != null ? r.getCreatedAt().getEpochSecond() : System.currentTimeMillis() / 1000);
        m.put("model", r.getModel());
        List<Map<String, Object>> choices = new ArrayList<>();
        if (r.getChoices() != null) {
            for (LlmChoice c : r.getChoices()) {
                Map<String, Object> msg = new LinkedHashMap<>();
                msg.put("role", "assistant");
                boolean calls = c.getMessage() != null && c.getMessage().hasToolCalls();
                String content = c.getMessage() == null ? null : c.getMessage().getContent();
                msg.put("content", calls && (content == null || content.isEmpty()) ? null : content);
                msg.put("refusal", c.getMessage() == null ? null : c.getMessage().getRefusal());
                if (calls) {
                    msg.put("tool_calls", ChatMessageDto.from(c.getMessage()).getToolCalls());
                }
                Map<String, Object> ch = new LinkedHashMap<>();
                ch.put("index", c.getIndex());
                ch.put("message", msg);
                ch.put("finish_reason", finishReason(c.getFinishReason(), calls));
                choices.add(ch);
            }
        }
        m.put("choices", choices);
        if (r.getUsage() != null) {
            m.put("usage", usage(r.getUsage()));
        }
        return m;
    }

    private static String finishReason(String f, boolean calls) {
        if (calls) {
            return "tool_calls";
        }
        if (f == null || f.isBlank()) {
            return "stop";
        }
        return switch (f.toLowerCase(Locale.ROOT)) {
            case "length", "max_tokens" -> "length";
            case "content_filter", "safety" -> "content_filter";
            case "tool_calls", "tool_use" -> "tool_calls";
            default -> "stop";
        };
    }

    static Map<String, Object> usage(LlmUsage u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("prompt_tokens", u.getPromptTokens());
        m.put("completion_tokens", u.getCompletionTokens());
        m.put("total_tokens", u.getTotalTokens());
        m.put("prompt_tokens_details", Map.of("cached_tokens", u.getCachedTokens()));
        m.put("completion_tokens_details", Map.of("reasoning_tokens", u.getReasoningTokens()));
        return m;
    }

    /** Chat fields with no internal counterpart: forwarded as provider options (adapters that know them use them). */
    private static final List<String> PASSTHROUGH = List.of("frequency_penalty", "presence_penalty", "logit_bias",
            "logprobs", "top_logprobs", "parallel_tool_calls", "service_tier", "verbosity", "prompt_cache_key",
            "prompt_cache_retention", "safety_identifier", "metadata", "store", "web_search_options", "prediction");

    /** Deprecated {@code functions} / {@code function_call} rewritten as {@code tools} / {@code tool_choice}. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> legacyFunctions(Map<String, Object> b) {
        if (b.get("tools") != null || !(b.get("functions") instanceof List<?> fs) || fs.isEmpty()) {
            return b;
        }
        Map<String, Object> c = new LinkedHashMap<>(b);
        List<Map<String, Object>> tools = new ArrayList<>();
        for (Object f : fs) {
            tools.add(Map.of("type", "function", "function", f));
        }
        c.put("tools", tools);
        Object fc = b.get("function_call");
        if (fc instanceof Map<?, ?> m && m.get("name") != null) {
            c.put("tool_choice", Map.of("type", "function", "function", Map.of("name", m.get("name"))));
        } else if (fc instanceof String s) {
            c.put("tool_choice", s);
        }
        return c;
    }

    /** OpenAI request body to the internal request; nothing is injected when absent (no default max_tokens). */
    static LlmChatRequest toChatRequest(Map<String, Object> body, Map<String, String> headers) {
        Map<String, Object> b = legacyFunctions(body);
        Object nObj = b.get("n");
        if (nObj instanceof Number n && n.intValue() > 1 && Boolean.TRUE.equals(b.get("stream"))) {
            throw new OpenAiBadRequest("n > 1 is not supported with stream", "n", "unsupported_parameter");
        }
        if (!(b.get("messages") instanceof List<?> raw) || raw.isEmpty()) {
            throw new OpenAiBadRequest("'messages' is a required property", "messages", "missing_required_parameter");
        }
        if (!(b.get("model") instanceof String model) || model.isBlank()) {
            throw new OpenAiBadRequest("'model' is a required property", "model", "missing_required_parameter");
        }
        List<LlmMessage> messages = new ArrayList<>();
        for (Object o : raw) {
            Map<String, Object> mm = new LinkedHashMap<>(MAPPER.convertValue(o, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}));
            if ("developer".equals(mm.get("role"))) {
                mm.put("role", "system");
            }
            messages.add(MAPPER.convertValue(mm, ChatMessageDto.class).toModel());
        }
        Map<String, Object> opts = new LinkedHashMap<>();
        if (b.get("x_llmate") instanceof Map<?, ?> x) {
            x.forEach((k, v) -> opts.put(String.valueOf(k), v));
        }
        if (nObj instanceof Number n && n.intValue() > 1) {
            opts.put("n", n.intValue());
        }
        for (String k : PASSTHROUGH) {
            if (b.get(k) != null) {
                opts.putIfAbsent(k, b.get(k));
            }
        }
        Map<String, String> fwd = ClientHeaders.forwardable(headers);
        if (!fwd.isEmpty() && !opts.containsKey(ClientHeaders.OPTION)) {
            opts.put(ClientHeaders.OPTION, fwd);
        }
        LlmChatRequest.Builder rb = LlmChatRequest.builder().model(model).messages(messages).noSamplingDefaults().providerOptions(opts);
        if (b.get("temperature") instanceof Number t) {
            rb.temperature(t.doubleValue());
        }
        if (b.get("top_p") instanceof Number t) {
            rb.topP(t.doubleValue());
        }
        Object mct = b.get("max_completion_tokens") != null ? b.get("max_completion_tokens") : b.get("max_tokens");
        if (mct instanceof Number t) {
            rb.maxTokens(t.intValue());
        }
        if (b.get("seed") instanceof Number t) {
            rb.seed(t.intValue());
        }
        if (b.get("user") instanceof String s) {
            rb.user(s);
        }
        if (b.get("reasoning_effort") instanceof String s) {
            rb.reasoningEffort(s);
        }
        Object stop = b.get("stop");
        if (stop instanceof String s) {
            rb.stop(List.of(s));
        } else if (stop instanceof List<?> l) {
            rb.stop(l.stream().map(String::valueOf).toList());
        }
        if (b.get("tools") instanceof List<?> l && !l.isEmpty()) {
            rb.tools(MAPPER.convertValue(l, new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {}));
        }
        if (b.get("tool_choice") != null) {
            try {
                rb.toolChoice(com.llmate.routing.ToolChoices.normalize(b.get("tool_choice")));
            } catch (com.llmate.routing.ToolChoices.InvalidToolChoice e) {
                throw new OpenAiBadRequest(e.getMessage(), "tool_choice", "invalid_value");
            }
        }
        if (b.get("response_format") instanceof Map<?, ?> rf && rf.get("type") instanceof String type && !"text".equals(type)) {
            rb.responseFormat(type);
            if ("json_schema".equals(type) && rf.get("json_schema") instanceof Map<?, ?> js && js.get("schema") != null) {
                try {
                    rb.responseSchema(MAPPER.writeValueAsString(js.get("schema")));
                } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                    throw new OpenAiBadRequest("invalid json_schema", "response_format", null);
                }
            }
        }
        return rb.build();
    }

    // ── embeddings ───────────────────────────────────────────────────

    @PostMapping("/embeddings")
    public ResponseEntity<Map<String, Object>> embeddings(@RequestBody Map<String, Object> body) {
        if (!(body.get("model") instanceof String model) || model.isBlank()) {
            throw new OpenAiBadRequest("'model' is a required property", "model", "missing_required_parameter");
        }
        List<String> inputs = new ArrayList<>();
        Object in = body.get("input");
        if (in instanceof String s) {
            inputs.add(s);
        } else if (in instanceof List<?> l && !l.isEmpty() && l.stream().allMatch(o -> o instanceof String)) {
            l.forEach(o -> inputs.add((String) o));
        } else if (in instanceof List<?> l && !l.isEmpty() && l.stream().allMatch(OpenAiController::isTokenId)) {
            inputs.add(ContextWindowCheck.decodeTokens(l.stream().map(o -> ((Number) o).intValue()).toList(), model));
        } else if (in instanceof List<?> l && !l.isEmpty() && l.stream().allMatch(o -> o instanceof List<?> t && !t.isEmpty()
                && t.stream().allMatch(OpenAiController::isTokenId))) {
            for (Object o : l) {
                inputs.add(ContextWindowCheck.decodeTokens(((List<?>) o).stream().map(x -> ((Number) x).intValue()).toList(), model));
            }
        } else if (in == null) {
            throw new OpenAiBadRequest("'input' is a required property", "input", "missing_required_parameter");
        } else {
            throw new OpenAiBadRequest("'input' must be a string, an array of strings, an array of tokens or an array of token arrays", "input", null);
        }
        boolean base64 = "base64".equals(body.get("encoding_format"));
        var res = gateway.embedWithMeta(new LlmEmbeddingRequest(null, model, inputs, null, null,
                body.get("dimensions") instanceof Number d ? d.intValue() : null,
                body.get("user") instanceof String u ? u : null, new LinkedHashMap<>(body)));
        var cost = gateway.costOfServed(res.servedBy(), res.value().getUsage());
        if (cost != null) {
            gateway.recordSpendOfServed(res.servedBy(), cost.total());
        }
        if (res.value().getWireBody() != null) {
            // a wire deployment answered: its body as is (base64 vectors, extra fields)
            return withRateLimit(ResponseEntity.ok(), gateway, res.servedBy()).contentType(MediaType.APPLICATION_JSON)
                    .body(res.value().getWireBody());
        }
        List<Map<String, Object>> data = new ArrayList<>();
        List<float[]> vs = res.value().getEmbeddings();
        for (int i = 0; i < vs.size(); i++) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("object", "embedding");
            e.put("index", i);
            e.put("embedding", base64 ? b64(vs.get(i)) : toList(vs.get(i)));
            data.add(e);
        }
        LlmUsage u = res.value().getUsage();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("object", "list");
        out.put("data", data);
        out.put("model", res.value().getModel() != null ? res.value().getModel() : model);
        out.put("usage", Map.of("prompt_tokens", u == null ? 0 : u.getPromptTokens(),
                "total_tokens", u == null ? 0 : u.getTotalTokens()));
        return withRateLimit(ResponseEntity.ok(), gateway, res.servedBy()).contentType(MediaType.APPLICATION_JSON).body(out);
    }

    private static boolean isTokenId(Object o) {
        return (o instanceof Integer || o instanceof Long) && ((Number) o).longValue() >= 0;
    }

    private static List<Float> toList(float[] v) {
        List<Float> l = new ArrayList<>(v.length);
        for (float f : v) {
            l.add(f);
        }
        return l;
    }

    private static String b64(float[] v) {
        ByteBuffer bb = ByteBuffer.allocate(v.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float f : v) {
            bb.putFloat(f);
        }
        return Base64.getEncoder().encodeToString(bb.array());
    }

    // ── moderations ──────────────────────────────────────────────────

    @PostMapping("/moderations")
    public ResponseEntity<Map<String, Object>> moderations(@RequestBody Map<String, Object> body) {
        List<String> texts = new ArrayList<>();
        boolean hasImage = false;
        Object in = body.get("input");
        if (in instanceof String s) {
            texts.add(s);
        } else if (in instanceof List<?> l && !l.isEmpty()) {
            for (Object o : l) {
                if (o instanceof String s) {
                    texts.add(s);
                } else if (o instanceof Map<?, ?> part && "text".equals(part.get("type")) && part.get("text") != null) {
                    texts.add(part.get("text").toString());
                } else if (o instanceof Map<?, ?> part && "image_url".equals(part.get("type"))) {
                    hasImage = true;
                } else {
                    throw new OpenAiBadRequest("'input' must be a string, an array of strings or of content parts", "input", null);
                }
            }
        } else {
            throw new OpenAiBadRequest("'input' is a required property", "input", "missing_required_parameter");
        }
        String model = body.get("model") instanceof String m && !m.isBlank() ? m : "omni-moderation-latest";
        if (hasImage) {
            // OpenAI: an array of parts is one multimodal input and gets one result; mixed strings are not allowed there
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> parts = (List<Map<String, Object>>) in;
            for (Object o : parts) {
                if (!(o instanceof Map)) {
                    throw new OpenAiBadRequest("'input' cannot mix strings and image parts", "input", null);
                }
            }
            var meta = gateway.moderateWithMeta(new LlmModerationRequest(null, model, null, parts));
            LlmModerationResponse r = meta.value();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("flagged", r.isFlagged());
            m.put("categories", r.getCategories() == null ? Map.of() : r.getCategories());
            m.put("category_scores", r.getScores() == null ? Map.of() : r.getScores());
            if (r.getAppliedInputTypes() != null) {
                m.put("category_applied_input_types", r.getAppliedInputTypes());
            }
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("id", "modr-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24));
            o.put("model", r.getModel() != null ? r.getModel() : model);
            o.put("results", List.of(m));
            return withRateLimit(ResponseEntity.ok(), gateway, meta.servedBy()).contentType(MediaType.APPLICATION_JSON).body(o);
        }
        List<Map<String, Object>> results = new ArrayList<>();
        String servedModel = model;
        String servedBy = null;
        for (String t : texts) {
            var meta = gateway.moderateWithMeta(new LlmModerationRequest(null, model, t));
            servedBy = meta.servedBy();
            LlmModerationResponse r = meta.value();
            if (r.getModel() != null) {
                servedModel = r.getModel();
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("flagged", r.isFlagged());
            m.put("categories", r.getCategories() == null ? Map.of() : r.getCategories());
            m.put("category_scores", r.getScores() == null ? Map.of() : r.getScores());
            if (r.getAppliedInputTypes() != null) {
                m.put("category_applied_input_types", r.getAppliedInputTypes());
            } else if (r.getCategories() != null && !r.getCategories().isEmpty() && String.valueOf(r.getModel()).contains("omni")) {
                // omni models report which input types each category looked at; text-only input here
                Map<String, Object> applied = new LinkedHashMap<>();
                r.getCategories().keySet().forEach(k -> applied.put(k, List.of("text")));
                m.put("category_applied_input_types", applied);
            }
            results.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", "modr-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24));
        out.put("model", servedModel);
        out.put("results", results);
        return withRateLimit(ResponseEntity.ok(), gateway, servedBy).contentType(MediaType.APPLICATION_JSON).body(out);
    }

    /**
     * Relays a streamed answer (image SSE events, speech chunks) of a wire deployment as it arrives, as LiteLLM relays the
     * upstream stream; other providers answer {@code refusal}. Image streams are priced from their {@code *.completed} events.
     */
    private ResponseEntity<?> relayStream(String path, Map<String, Object> body, String model, OpenAiBadRequest refusal,
            int speechChars, jakarta.servlet.http.HttpServletResponse http) throws java.io.IOException {
        var req = new com.llmate.model.LlmPassthroughRequest("POST", path, null, "application/json", null, m -> {
            Map<String, Object> b = new LinkedHashMap<>(body);
            b.put("model", m);
            try {
                return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(b);
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }, true);
        return relayRequest(req, path, model, refusal, speechChars, http);
    }

    private ResponseEntity<?> relayRequest(com.llmate.model.LlmPassthroughRequest req, String path, String model,
            OpenAiBadRequest refusal, int speechChars, jakarta.servlet.http.HttpServletResponse http) throws java.io.IOException {
        com.llmate.gateway.NonChatCallLoop.OpResult<com.llmate.model.LlmPassthroughResponse> meta;
        try {
            meta = gateway.passthroughWithMeta(model, req, Set.of());
        } catch (com.llmate.exception.LlmNoProviderFoundException | com.llmate.exception.LlmNoDeploymentException
                | UnsupportedOperationException e) {
            throw refusal;
        }
        if (speechChars > 0) {
            gateway.recordSpendOfServed(meta.servedBy(), gateway.characterCostOfServed(meta.servedBy(), speechChars));
        }
        var up = meta.value();
        // written straight to the servlet response: a ResponseEntity<?> cannot carry a StreamingResponseBody
        var ok = withRateLimit(ResponseEntity.ok(), gateway, meta.servedBy());
        ok.build().getHeaders().forEach((k, v) -> v.forEach(x -> http.addHeader(k, x)));
        http.setStatus(200);
        if (up.contentType() != null) {
            http.setContentType(up.contentType());
        }
        boolean images = path.startsWith("/images/");
        var tail = new StringBuilder();
        int completed = 0;
        String size = null;
        String quality = null;
        try (var in = up.stream(); var os = http.getOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                os.flush();
                if (images) {
                    // a copy of the text, scanned line by line for the final events (the relayed bytes are untouched)
                    tail.append(new String(buf, 0, n, java.nio.charset.StandardCharsets.ISO_8859_1));
                    int nl;
                    while ((nl = tail.indexOf("\n")) >= 0) {
                        String line = tail.substring(0, nl).trim();
                        tail.delete(0, nl + 1);
                        if (line.startsWith("data:") && line.contains(".completed\"")) {
                            try {
                                var ev = new com.fasterxml.jackson.databind.ObjectMapper().readTree(line.substring(5).trim());
                                completed++;
                                if (ev.hasNonNull("size")) {
                                    size = ev.get("size").asText();
                                }
                                if (ev.hasNonNull("quality")) {
                                    quality = ev.get("quality").asText();
                                }
                            } catch (java.io.IOException ignored) {
                                // not an event we understand: relayed all the same
                            }
                        }
                    }
                }
            }
        } finally {
            if (completed > 0) {
                try {
                    gateway.recordSpendOfServed(meta.servedBy(), gateway.imageCostOfServed(meta.servedBy(), completed, size, quality));
                } catch (RuntimeException ignored) {
                    // unpriced model
                }
            }
        }
        return null;
    }

    // ── audio speech ─────────────────────────────────────────────────

    @PostMapping("/audio/speech")
    public ResponseEntity<?> audioSpeech(@RequestBody Map<String, Object> body,
            jakarta.servlet.http.HttpServletResponse http) throws java.io.IOException {
        if (!(body.get("input") instanceof String input) || input.isBlank()) {
            throw new OpenAiBadRequest("'input' is a required property", "input", "missing_required_parameter");
        }
        if (!(body.get("model") instanceof String model) || model.isBlank()) {
            throw new OpenAiBadRequest("'model' is a required property", "model", "missing_required_parameter");
        }
        Object v = body.get("voice");
        String voice = v instanceof String s ? s : v instanceof Map<?, ?> m && m.get("id") != null ? m.get("id").toString() : null;
        if (voice == null || voice.isBlank()) {
            throw new OpenAiBadRequest("'voice' is a required property", "voice", "missing_required_parameter");
        }
        String format = body.get("response_format") instanceof String f ? f : "mp3";
        if (!Set.of("mp3", "opus", "aac", "flac", "wav", "pcm").contains(format)) {
            throw new OpenAiBadRequest("unsupported response_format '" + format + "'", "response_format", "invalid_value");
        }
        if ("sse".equals(body.get("stream_format"))) {
            var refusal = new OpenAiBadRequest("stream_format 'sse' needs an openai-passthrough deployment", "stream_format",
                    "unsupported_value");
            return relayStream("/audio/speech", body, model, refusal, input.length(), http);
        }
        float speed = body.get("speed") instanceof Number n ? n.floatValue() : 1.0f;
        var meta = gateway.textToSpeechWithMeta(new LlmTtsRequest(null, model, input, voice, speed, format,
                body.get("instructions") instanceof String ins && !ins.isBlank() ? ins : null), null, null, null);
        LlmTtsResponse r = meta.value();
        Double cost = gateway.characterCostOfServed(meta.servedBy(), input.length());
        gateway.recordSpendOfServed(meta.servedBy(), cost);
        String mt = switch (r.getFormat() == null ? format : r.getFormat()) {
            case "wav" -> "audio/wav";
            case "opus" -> "audio/opus";
            case "aac" -> "audio/aac";
            case "flac" -> "audio/flac";
            case "pcm" -> "audio/pcm";
            default -> "audio/mpeg";
        };
        return withRateLimit(ResponseEntity.ok(), gateway, meta.servedBy()).contentType(MediaType.parseMediaType(mt)).body(r.getAudio());
    }

    // ── audio transcriptions ─────────────────────────────────────────

    private static final Set<String> TRANSCRIPTION_FORMATS = Set.of("json", "text", "srt", "vtt", "verbose_json");

    /** OpenAI multipart body: {@code file} (required), {@code model} (required), {@code language}, {@code prompt}, ... */
    @PostMapping(value = "/audio/transcriptions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> audioTranscriptions(
            @RequestParam(value = "file", required = false) org.springframework.web.multipart.MultipartFile file,
            @RequestParam(value = "model", required = false) String model,
            @RequestParam(value = "language", required = false) String language,
            @RequestParam(value = "prompt", required = false) String prompt,
            @RequestParam(value = "response_format", required = false) String responseFormat,
            @RequestParam(value = "temperature", required = false) Float temperature,
            @RequestParam(value = "stream", required = false) Boolean stream,
            jakarta.servlet.http.HttpServletRequest http,
            jakarta.servlet.http.HttpServletResponse httpResponse) throws java.io.IOException {
        String extra = Boolean.TRUE.equals(stream) ? "stream" : null;
        for (String n : List.of("timestamp_granularities", "include", "chunking_strategy", "known_speaker_names",
                "known_speaker_references")) {
            if (extra == null && (http.getParameter(n) != null || http.getParameter(n + "[]") != null)) {
                extra = n;
            }
        }
        if (extra != null) {
            return forwardTranscription(http, httpResponse, model, extra, Boolean.TRUE.equals(stream));
        }
        return audioText(file, model, language, prompt, responseFormat, temperature, false);
    }

    /**
     * Fields LLMate cannot produce itself (word timestamps, diarization, logprobs, {@code stream}) are forwarded as the
     * multipart arrived to an {@code openai-passthrough} deployment, as with streamed images; other groups answer 400.
     */
    private ResponseEntity<?> forwardTranscription(jakarta.servlet.http.HttpServletRequest http,
            jakarta.servlet.http.HttpServletResponse httpResponse, String model, String field, boolean stream)
            throws java.io.IOException {
        if (model == null || model.isBlank()) {
            throw new OpenAiBadRequest("'model' is a required property", "model", "missing_required_parameter");
        }
        var refusal = new OpenAiBadRequest("'" + field + "' is not supported on audio transcriptions without an"
                + " openai-passthrough deployment", field, "unsupported_parameter");
        var mp = MultipartBody.of(http);
        var req = new com.llmate.model.LlmPassthroughRequest("POST", "/audio/transcriptions", null, mp.contentType(),
                mp.build().apply(null), mp.build(), stream);
        if (stream) {
            return relayRequest(req, "/audio/transcriptions", model, refusal, 0, httpResponse);
        }
        com.llmate.gateway.NonChatCallLoop.OpResult<com.llmate.model.LlmPassthroughResponse> meta;
        try {
            meta = gateway.passthroughWithMeta(model, req, Set.of());
        } catch (com.llmate.exception.LlmNoProviderFoundException | com.llmate.exception.LlmNoDeploymentException
                | UnsupportedOperationException e) {
            throw refusal;
        }
        var r = meta.value();
        if (r.status() / 100 == 2) {
            try {
                var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(r.body());
                if (json.path("duration").isNumber()) {
                    gateway.recordSpendOfServed(meta.servedBy(), gateway.secondCostOfServed(meta.servedBy(), json.get("duration").asDouble()));
                }
            } catch (java.io.IOException | RuntimeException ignored) {
                // text / srt / vtt bodies, or an unpriced model
            }
        }
        var ok = withRateLimit(ResponseEntity.status(r.status()), gateway, meta.servedBy());
        if (r.contentType() != null) {
            ok.contentType(MediaType.parseMediaType(r.contentType()));
        }
        return ok.body(r.body());
    }

    /** OpenAI multipart translation: as transcriptions without {@code language}; the output is English text. */
    @PostMapping(value = "/audio/translations", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> audioTranslations(
            @RequestParam(value = "file", required = false) org.springframework.web.multipart.MultipartFile file,
            @RequestParam(value = "model", required = false) String model,
            @RequestParam(value = "prompt", required = false) String prompt,
            @RequestParam(value = "response_format", required = false) String responseFormat,
            @RequestParam(value = "temperature", required = false) Float temperature,
            jakarta.servlet.http.HttpServletRequest http) throws java.io.IOException {
        refuseUnsupportedAudioFields(http);
        return audioText(file, model, null, prompt, responseFormat, temperature, true);
    }

    /** Fields that would change the output are refused (400) rather than silently ignored; {@code name} and {@code name[]} both match. */
    private static void refuseUnsupportedAudioFields(jakarta.servlet.http.HttpServletRequest http, String... names) {
        for (String n : names) {
            if (http.getParameter(n) != null || http.getParameter(n + "[]") != null) {
                throw new OpenAiBadRequest("'" + n + "' is not supported on audio transcriptions", n, "unsupported_parameter");
            }
        }
    }

    private ResponseEntity<?> audioText(org.springframework.web.multipart.MultipartFile file, String model, String language,
            String prompt, String responseFormat, Float temperature, boolean translate) throws java.io.IOException {
        if (file == null || file.isEmpty()) {
            throw new OpenAiBadRequest("'file' is a required property", "file", "missing_required_parameter");
        }
        if (model == null || model.isBlank()) {
            throw new OpenAiBadRequest("'model' is a required property", "model", "missing_required_parameter");
        }
        String fmt = responseFormat == null || responseFormat.isBlank() ? "json" : responseFormat;
        if (!TRANSCRIPTION_FORMATS.contains(fmt)) {
            throw new OpenAiBadRequest("unsupported response_format '" + fmt + "'", "response_format", "invalid_value");
        }
        String name = file.getOriginalFilename() == null || file.getOriginalFilename().isBlank() ? "audio"
                : file.getOriginalFilename();
        // the upstream reads the audio format from the file name
        var audio = new org.springframework.core.io.ByteArrayResource(file.getBytes()) {
            @Override
            public String getFilename() {
                return name;
            }
        };
        var request = new LlmTranscriptionRequest(null, model, audio, language, prompt, fmt, temperature);
        var meta = translate ? gateway.translateWithMeta(request, null, null, Set.of())
                : gateway.transcribeWithMeta(request, null, null, Set.of());
        LlmTranscriptionResponse r = meta.value();
        ResponseEntity.BodyBuilder ok = withRateLimit(ResponseEntity.ok(), gateway, meta.servedBy());
        Double cost = gateway.transcriptionCostOfServed(meta.servedBy(), r);
        gateway.recordSpendOfServed(meta.servedBy(), cost);
        if (fmt.equals("text")) {
            return ok.contentType(MediaType.TEXT_PLAIN).body(r.getText());
        }
        if (fmt.equals("srt") || fmt.equals("vtt")) {
            if (r.getSegments() == null || r.getSegments().isEmpty()) {
                throw new OpenAiBadRequest("response_format '" + fmt + "' needs segment timestamps, which this provider"
                        + " did not return", "response_format", "unsupported_value");
            }
            return ok.contentType(MediaType.TEXT_PLAIN)
                    .body(com.llmate.controller.LlmController.subtitles(r.getSegments(), fmt.equals("vtt")));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("text", r.getText());
        if (fmt.equals("verbose_json")) {
            out.put("task", translate ? "translate" : "transcribe");
            if (r.getLanguage() != null) {
                out.put("language", r.getLanguage());
            }
            if (r.getDuration() != null) {
                out.put("duration", r.getDuration());
            }
            if (r.getSegments() != null) {
                out.put("segments", r.getSegments());
            }
        }
        return ok.contentType(MediaType.APPLICATION_JSON).body(out);
    }

    // ── images ───────────────────────────────────────────────────────

    private static final Set<String> IMAGE_OPTIONS = Set.of("response_format", "background", "output_format",
            "output_compression", "moderation", "user");

    @PostMapping("/images/generations")
    public ResponseEntity<?> imageGenerations(@RequestBody Map<String, Object> body,
            jakarta.servlet.http.HttpServletResponse http) throws java.io.IOException {
        if (!(body.get("prompt") instanceof String prompt) || prompt.isBlank()) {
            throw new OpenAiBadRequest("'prompt' is a required property", "prompt", "missing_required_parameter");
        }
        if (Boolean.TRUE.equals(body.get("stream"))) {
            var refusal = new OpenAiBadRequest("'stream' on image generation needs an openai-passthrough deployment", "stream",
                    "unsupported_parameter");
            return relayStream("/images/generations", body, body.get("model") instanceof String m ? m : "dall-e-2", refusal, 0, http);
        }
        Map<String, Object> options = new LinkedHashMap<>();
        for (String k : IMAGE_OPTIONS) {
            if (body.get(k) != null) {
                options.put(k, body.get(k));
            }
        }
        // nothing injected when absent: quality / style / size depend on the model (gpt-image-1 vs dall-e-3)
        LlmImageRequest req = new LlmImageRequest(null, prompt,
                body.get("model") instanceof String m ? m : "dall-e-2",
                body.get("n") instanceof Number n ? n.intValue() : 1,
                body.get("size") instanceof String z ? z : null,
                body.get("quality") instanceof String q ? q : null,
                body.get("style") instanceof String st ? st : null, options, new LinkedHashMap<>(body));
        var meta = gateway.generateImageWithMeta(req);
        LlmImageResponse r = meta.value();
        Double cost = gateway.imageCostOfServed(meta.servedBy(), r.getImages().size(), req.getSize(), req.getQuality());
        gateway.recordSpendOfServed(meta.servedBy(), cost);
        if (r.getWireBody() != null) {
            return withRateLimit(ResponseEntity.ok(), gateway, meta.servedBy()).contentType(MediaType.APPLICATION_JSON).body(r.getWireBody());
        }
        List<Map<String, Object>> data = new ArrayList<>();
        for (var img : r.getImages()) {
            Map<String, Object> d = new LinkedHashMap<>();
            if (img.getB64Json() != null) {
                d.put("b64_json", img.getB64Json());
            }
            if (img.getUrl() != null) {
                d.put("url", img.getUrl());
            }
            if (img.getRevisedPrompt() != null) {
                d.put("revised_prompt", img.getRevisedPrompt());
            }
            data.add(d);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created", r.getCreatedAt() != null ? r.getCreatedAt().getEpochSecond() : System.currentTimeMillis() / 1000);
        out.put("data", data);
        return withRateLimit(ResponseEntity.ok(), gateway, meta.servedBy()).contentType(MediaType.APPLICATION_JSON).body(out);
    }

    // ── models ───────────────────────────────────────────────────────

    /** Names a client may pass as {@code model}: model groups and visible aliases. */
    private TreeSet<String> modelNames() {
        TreeSet<String> names = new TreeSet<>(gateway.router().deployments().groups());
        names.addAll(props.getRouting().visibleAliases().keySet());
        return names;
    }

    private Map<String, Object> modelObject(String id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("object", "model");
        m.put("created", MODEL_CREATED);
        m.put("owned_by", ownedBy(id));
        return m;
    }

    /**
     * LiteLLM reports the provider of the model as {@code owned_by}: the provider type of the group's first deployment.
     * Aliases and unknown names keep {@code llmate}.
     */
    private String ownedBy(String id) {
        var reg = gateway.router().deployments();
        List<com.llmate.routing.Deployment> ds = reg.groups().contains(id) ? reg.deployments(id) : List.of();
        return ds.isEmpty() ? "llmate" : ds.get(0).providerType();
    }

    @GetMapping("/models")
    public Map<String, Object> models() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("object", "list");
        out.put("data", modelNames().stream().map(this::modelObject).toList());
        return out;
    }

    @GetMapping("/models/{*id}")
    public Map<String, Object> model(@PathVariable String id) {
        String name = id.startsWith("/") ? id.substring(1) : id;
        for (String n : modelNames()) {
            if (n.equalsIgnoreCase(name)) {
                return modelObject(n);
            }
        }
        throw new LlmException(LlmErrorCode.LLM_PROVIDER_NOT_FOUND, "The model '" + name + "' does not exist");
    }
}
