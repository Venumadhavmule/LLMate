package com.llmate.openai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmate.exception.LlmErrorCode;
import com.llmate.exception.LlmException;
import com.llmate.gateway.LlmGateway;
import com.llmate.model.*;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.*;

/**
 * Stateless OpenAI Responses API ({@code POST /v1/responses}), bridged to the chat path: the request is translated to
 * a chat-completions body (same routing, fallbacks, limits, cost), the answer is translated back to {@code output}
 * items. Not supported (400): {@code store}-backed features ({@code previous_response_id}, {@code conversation}),
 * {@code background}, and built-in tools (only {@code function} tools are bridged).
 */
@RestController
@RequestMapping("/v1")
public class OpenAiResponsesController {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final LlmGateway gateway;
    private final ResponseStore store;
    private final ConversationStore conversations;

    @org.springframework.beans.factory.annotation.Autowired
    public OpenAiResponsesController(LlmGateway gateway, ResponseStore store, ConversationStore conversations) {
        this.gateway = gateway;
        this.store = store;
        this.conversations = conversations;
    }

    public OpenAiResponsesController(LlmGateway gateway) {
        this(gateway, new ResponseStore(), new ConversationStore());
    }

    @PostMapping("/responses")
    public Mono<ResponseEntity<Object>> responses(@RequestBody Map<String, Object> body,
            @RequestHeader Map<String, String> headers) {
        String convId = conversationId(body);
        List<Map<String, Object>> history = convId != null ? conversationHistory(convId) : historyOf(body);
        Map<String, Object> chatBody = toChatBody(body, history);
        LlmChatRequest req = OpenAiController.toChatRequest(chatBody, headers);
        boolean stream = Boolean.TRUE.equals(body.get("stream"));
        boolean keep = !Boolean.FALSE.equals(body.get("store"));
        String respId = newId("resp_");
        List<Map<String, Object>> inputs = inputItems(body);
        Saver saver = (resp, answer) -> {
            if (convId != null) {
                resp.put("conversation", Map.of("id", convId));
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> out = (List<Map<String, Object>>) resp.get("output");
                var c = conversations.load(convId);
                if (c.isPresent()) {
                    c.get().items().addAll(inputs);
                    c.get().items().addAll(out);
                    conversations.save(c.get());
                }
            }
            if (keep) {
                store.save(respId, new ResponseStore.Entry(resp, inputs, transcript(chatBody, answer)));
            }
        };
        if (!stream) {
            return Mono.fromCallable(() -> {
                LlmChatResponse r = gateway.chat(req);
                boolean cut = r.getChoices() != null && !r.getChoices().isEmpty() && r.getChoices().get(0).getFinishReason() != null
                        && Set.of("length", "max_tokens").contains(r.getChoices().get(0).getFinishReason().toLowerCase(Locale.ROOT));
                List<Map<String, Object>> output = outputOf(r);
                Map<String, Object> resp = response(body, respId, r.getModel(), seconds(r),
                        cut ? "incomplete" : "completed", cut ? "max_output_tokens" : null, output, r.getUsage());
                saver.save(resp, answerOf(output));
                return OpenAiController.withRateLimit(ResponseEntity.ok(), gateway, r.getServedBy())
                        .contentType(MediaType.APPLICATION_JSON).<Object>body(resp);
            }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
        }
        return gateway.chatStreamPlanAsync(req).map(plan -> OpenAiController.withRateLimit(ResponseEntity.ok(), gateway, plan.primary())
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .header("x-llmate-primary", plan.primary())
                .<Object>body(sse(plan.flux(), body, req.getModel(), respId, saver)));
    }

    /** Called with the final response and the assistant chat message once an answer is complete. */
    @FunctionalInterface
    interface Saver {
        void save(Map<String, Object> response, Map<String, Object> assistantMessage);
    }

    @GetMapping("/responses/{id}")
    public Map<String, Object> get(@PathVariable String id) {
        return entry(id).response();
    }

    @DeleteMapping("/responses/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        entry(id);
        store.delete(id);
        return Map.of("id", id, "object", "response", "deleted", true);
    }

    @PostMapping("/responses/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable String id) {
        entry(id);
        throw new OpenAiController.OpenAiBadRequest("Only responses created with the background parameter set to true can be cancelled.",
                null, "invalid_request_error");
    }

    @GetMapping("/responses/{id}/input_items")
    public Map<String, Object> inputItems(@PathVariable String id, @RequestParam(defaultValue = "20") int limit,
            @RequestParam(defaultValue = "desc") String order) {
        List<Map<String, Object>> items = new ArrayList<>(entry(id).inputItems());
        if ("desc".equalsIgnoreCase(order)) {
            Collections.reverse(items);
        }
        boolean more = items.size() > limit;
        List<Map<String, Object>> page = items.subList(0, Math.max(0, Math.min(limit, items.size())));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("object", "list");
        out.put("data", page);
        out.put("first_id", page.isEmpty() ? null : page.get(0).get("id"));
        out.put("last_id", page.isEmpty() ? null : page.get(page.size() - 1).get("id"));
        out.put("has_more", more);
        return out;
    }

    /** Prompt size of the request that {@code POST /responses} would send (estimate, like the context-window check). */
    @PostMapping("/responses/input_tokens")
    public Map<String, Object> inputTokens(@RequestBody Map<String, Object> body, @RequestHeader Map<String, String> headers) {
        LlmChatRequest req = OpenAiController.toChatRequest(toChatBody(body, historyOf(body)), headers);
        int n = com.llmate.routing.ContextWindowCheck.estimateTokens(req, req.getModel());
        return Map.of("object", "response.input_tokens", "input_tokens", n);
    }

    private ResponseStore.Entry entry(String id) {
        return entry(id, "response_id");
    }

    private ResponseStore.Entry entry(String id, String param) {
        return store.load(id).orElseThrow(() -> new OpenAiController.OpenAiNotFound("Response with id '" + id + "' not found.", param));
    }

    private static String conversationId(Map<String, Object> body) {
        Object c = body.get("conversation");
        if (c instanceof String s) {
            return s;
        }
        return c instanceof Map<?, ?> m && m.get("id") != null ? m.get("id").toString() : null;
    }

    /** Conversation items as chat messages. */
    private List<Map<String, Object>> conversationHistory(String id) {
        var c = conversations.load(id).orElseThrow(
                () -> new OpenAiController.OpenAiNotFound("Conversation with id '" + id + "' not found.", "conversation"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> item : c.items()) {
            addItem(out, item);
        }
        return out;
    }

    private List<Map<String, Object>> historyOf(Map<String, Object> body) {
        if (body.get("previous_response_id") instanceof String prev) {
            return entry(prev, "previous_response_id").history();
        }
        return List.of();
    }

    /** Chat transcript to keep: everything sent except the {@code instructions} system message, plus the answer. */
    private static List<Map<String, Object>> transcript(Map<String, Object> chatBody, Map<String, Object> answer) {
        List<Map<String, Object>> out = new ArrayList<>();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sent = (List<Map<String, Object>>) chatBody.get("messages");
        boolean skipFirst = Boolean.TRUE.equals(chatBody.get("_instructions"));
        for (int i = skipFirst ? 1 : 0; i < sent.size(); i++) {
            out.add(sent.get(i));
        }
        out.add(answer);
        return out;
    }

    /** The assistant chat message equivalent to the output items. */
    private static Map<String, Object> answerOf(List<Map<String, Object>> output) {
        StringBuilder text = new StringBuilder();
        List<LlmToolCall> calls = new ArrayList<>();
        for (Map<String, Object> it : output) {
            if ("message".equals(it.get("type")) && it.get("content") instanceof List<?> parts) {
                for (Object p : parts) {
                    if (p instanceof Map<?, ?> pm && pm.get("text") != null) {
                        text.append(pm.get("text"));
                    }
                }
            } else if ("function_call".equals(it.get("type"))) {
                calls.add(new LlmToolCall((String) it.get("call_id"), (String) it.get("name"), (String) it.get("arguments")));
            }
        }
        return assistantMessage(text.toString(), calls);
    }

    private static Map<String, Object> assistantMessage(String text, List<LlmToolCall> calls) {
        Map<String, Object> m = msg("assistant", text);
        if (!calls.isEmpty()) {
            List<Map<String, Object>> tcs = new ArrayList<>();
            for (LlmToolCall t : calls) {
                tcs.add(Map.of("id", String.valueOf(t.id()), "type", "function",
                        "function", Map.of("name", t.name(), "arguments", t.arguments() == null ? "{}" : t.arguments())));
            }
            m.put("tool_calls", tcs);
        }
        return m;
    }

    /** The request {@code input} as items with ids (what {@code GET .../input_items} lists). */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> inputItems(Map<String, Object> body) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (body.get("input") instanceof String s) {
            out.add(Map.of("id", newId("msg_"), "type", "message", "role", "user",
                    "content", List.of(Map.of("type", "input_text", "text", s))));
        } else if (body.get("input") instanceof List<?> l) {
            for (Object o : l) {
                Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) o);
                String type = m.get("type") instanceof String t ? t : "message";
                m.putIfAbsent("type", type);
                if (!(m.get("id") instanceof String)) {
                    m.put("id", newId("message".equals(type) ? "msg_" : "function_call".equals(type) ? "fc_" : "fco_"));
                }
                if ("message".equals(type) && m.get("content") instanceof String text) {
                    m.put("content", List.of(Map.of("type", "input_text", "text", text)));
                }
                out.add(m);
            }
        }
        return out;
    }

    // ── request translation ──────────────────────────────────────────

    /** Responses request body to a chat-completions body (OpenAI shape), consumed by {@code toChatRequest}. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> toChatBody(Map<String, Object> b, List<Map<String, Object>> history) {
        if (b.get("previous_response_id") != null && b.get("conversation") != null) {
            throw new OpenAiController.OpenAiBadRequest("use either 'previous_response_id' or 'conversation'", "conversation", null);
        }
        if (Boolean.TRUE.equals(b.get("background"))) {
            throw new OpenAiController.OpenAiBadRequest("'background' is not supported", "background", "unsupported_parameter");
        }
        Map<String, Object> c = new LinkedHashMap<>();
        for (String k : List.of("model", "temperature", "top_p", "user", "seed", "x_llmate", "stream")) {
            if (b.get(k) != null) {
                c.put(k, b.get(k));
            }
        }
        if (b.get("max_output_tokens") != null) {
            c.put("max_completion_tokens", b.get("max_output_tokens"));
        }
        List<Map<String, Object>> messages = new ArrayList<>();
        if (b.get("instructions") instanceof String s && !s.isBlank()) {
            messages.add(msg("system", s));
            c.put("_instructions", true);
        }
        messages.addAll(history);
        Object input = b.get("input");
        if (input instanceof String s) {
            messages.add(msg("user", s));
        } else if (input instanceof List<?> items) {
            for (Object o : items) {
                if (!(o instanceof Map<?, ?> raw)) {
                    throw new OpenAiController.OpenAiBadRequest("'input' items must be objects", "input", null);
                }
                addItem(messages, (Map<String, Object>) raw);
            }
        } else {
            throw new OpenAiController.OpenAiBadRequest("'input' is a required property", "input", "missing_required_parameter");
        }
        if (messages.size() == history.size() + (c.containsKey("_instructions") ? 1 : 0)) {
            throw new OpenAiController.OpenAiBadRequest("'input' is empty", "input", null);
        }
        c.put("messages", messages);
        if (b.get("tools") instanceof List<?> tools && !tools.isEmpty()) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object t : tools) {
                Map<String, Object> tm = (Map<String, Object>) t;
                if (!"function".equals(tm.get("type"))) {
                    throw new OpenAiController.OpenAiBadRequest("tool type '" + tm.get("type") + "' is not supported (function tools only)",
                            "tools", "unsupported_parameter");
                }
                Map<String, Object> fn = new LinkedHashMap<>();
                for (String k : List.of("name", "description", "parameters", "strict")) {
                    if (tm.get(k) != null) {
                        fn.put(k, tm.get(k));
                    }
                }
                out.add(Map.of("type", "function", "function", fn));
            }
            c.put("tools", out);
        }
        Object tc = b.get("tool_choice");
        if (tc instanceof Map<?, ?> m && "function".equals(m.get("type")) && m.get("name") != null) {
            c.put("tool_choice", Map.of("type", "function", "function", Map.of("name", m.get("name"))));
        } else if (tc != null) {
            c.put("tool_choice", tc);
        }
        if (b.get("reasoning") instanceof Map<?, ?> r && r.get("effort") != null) {
            c.put("reasoning_effort", r.get("effort"));
        }
        if (b.get("text") instanceof Map<?, ?> t && t.get("format") instanceof Map<?, ?> f && f.get("type") instanceof String type) {
            if ("json_schema".equals(type)) {
                Map<String, Object> js = new LinkedHashMap<>();
                js.put("name", f.get("name"));
                js.put("schema", f.get("schema"));
                c.put("response_format", Map.of("type", "json_schema", "json_schema", js));
            } else if ("json_object".equals(type)) {
                c.put("response_format", Map.of("type", "json_object"));
            }
        }
        return c;
    }

    private static Map<String, Object> msg(String role, Object content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static void addItem(List<Map<String, Object>> messages, Map<String, Object> item) {
        String type = item.get("type") instanceof String s ? s : "message";
        switch (type) {
            case "message" -> {
                String role = String.valueOf(item.getOrDefault("role", "user"));
                messages.add(msg(role, partsOf(item.get("content"))));
            }
            case "function_call" -> {
                Map<String, Object> fn = new LinkedHashMap<>();
                fn.put("name", item.get("name"));
                fn.put("arguments", item.get("arguments") == null ? "{}" : item.get("arguments"));
                Map<String, Object> call = new LinkedHashMap<>();
                call.put("id", item.get("call_id"));
                call.put("type", "function");
                call.put("function", fn);
                Map<String, Object> last = messages.isEmpty() ? null : messages.get(messages.size() - 1);
                if (last != null && "assistant".equals(last.get("role")) && last.get("tool_calls") instanceof List<?> l) {
                    ((List<Object>) l).add(call);
                } else {
                    Map<String, Object> m = msg("assistant", "");
                    m.put("tool_calls", new ArrayList<>(List.of(call)));
                    messages.add(m);
                }
            }
            case "function_call_output" -> {
                Map<String, Object> m = msg("tool", item.get("output") == null ? "" : item.get("output").toString());
                m.put("tool_call_id", item.get("call_id"));
                messages.add(m);
            }
            case "reasoning", "item_reference" -> {
                // encrypted / referenced items carry nothing a chat provider can use
            }
            default -> throw new OpenAiController.OpenAiBadRequest("input item type '" + type + "' is not supported",
                    "input", "unsupported_parameter");
        }
    }

    /** Responses content (string or {@code input_text|output_text|input_image} parts) as chat content. */
    private static Object partsOf(Object content) {
        if (!(content instanceof List<?> parts)) {
            return content == null ? "" : content;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : parts) {
            if (!(o instanceof Map<?, ?> p)) {
                continue;
            }
            String t = String.valueOf(p.get("type"));
            if (("input_text".equals(t) || "output_text".equals(t) || "text".equals(t)) && p.get("text") != null) {
                out.add(Map.of("type", "text", "text", p.get("text")));
            } else if ("input_image".equals(t) && p.get("image_url") != null) {
                out.add(Map.of("type", "image_url", "image_url", Map.of("url", p.get("image_url"))));
            } else if ("input_file".equals(t) || "input_audio".equals(t)) {
                throw new OpenAiController.OpenAiBadRequest("content part '" + t + "' is not supported", "input", "unsupported_parameter");
            }
        }
        return out;
    }

    // ── response translation ─────────────────────────────────────────

    private static String newId(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "");
    }

    private static long seconds(LlmChatResponse r) {
        return r.getCreatedAt() != null ? r.getCreatedAt().getEpochSecond() : System.currentTimeMillis() / 1000;
    }

    /** Output items of a blocking answer, plus the {@code incomplete} marker when the answer was cut by length. */
    private static List<Map<String, Object>> outputOf(LlmChatResponse r) {
        String text = "";
        List<LlmToolCall> calls = List.of();
        if (r.getChoices() != null && !r.getChoices().isEmpty() && r.getChoices().get(0).getMessage() != null) {
            LlmMessage m = r.getChoices().get(0).getMessage();
            text = m.getContent() == null ? "" : m.getContent();
            calls = m.hasToolCalls() ? m.getToolCalls() : List.of();
        }
        return items(text, calls);
    }

    private static List<Map<String, Object>> items(String text, List<LlmToolCall> calls) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!text.isEmpty() || calls.isEmpty()) {
            out.add(messageItem(newId("msg_"), text, "completed"));
        }
        for (LlmToolCall t : calls) {
            out.add(functionCallItem(newId("fc_"), t, "completed"));
        }
        return out;
    }

    private static Map<String, Object> messageItem(String id, String text, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("type", "message");
        m.put("status", status);
        m.put("role", "assistant");
        m.put("content", "completed".equals(status) || !text.isEmpty() ? List.of(textPart(text)) : List.of());
        return m;
    }

    private static Map<String, Object> textPart(String text) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", "output_text");
        p.put("text", text);
        p.put("annotations", List.of());
        return p;
    }

    private static Map<String, Object> functionCallItem(String id, LlmToolCall t, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("type", "function_call");
        m.put("status", status);
        m.put("call_id", t.id());
        m.put("name", t.name());
        m.put("arguments", t.arguments());
        return m;
    }

    static Map<String, Object> usage(LlmUsage u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("input_tokens", u.getPromptTokens());
        m.put("input_tokens_details", Map.of("cached_tokens", u.getCachedTokens()));
        m.put("output_tokens", u.getCompletionTokens());
        m.put("output_tokens_details", Map.of("reasoning_tokens", u.getReasoningTokens()));
        m.put("total_tokens", u.getTotalTokens());
        return m;
    }

    /** The {@code response} object: request echo plus {@code output} and {@code usage}. */
    static Map<String, Object> response(Map<String, Object> req, String id, String model, long created, String status,
            String incompleteReason, List<Map<String, Object>> output, LlmUsage usage) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("object", "response");
        m.put("created_at", created);
        m.put("status", status);
        m.put("error", null);
        m.put("incomplete_details", incompleteReason == null ? null : Map.of("reason", incompleteReason));
        m.put("instructions", req.get("instructions"));
        m.put("max_output_tokens", req.get("max_output_tokens"));
        m.put("model", model != null ? model : req.get("model"));
        m.put("output", output);
        m.put("parallel_tool_calls", req.getOrDefault("parallel_tool_calls", true));
        m.put("previous_response_id", req.get("previous_response_id"));
        m.put("conversation", conversationId(req) == null ? null : Map.of("id", conversationId(req)));
        m.put("store", !Boolean.FALSE.equals(req.get("store")));
        m.put("temperature", req.get("temperature"));
        m.put("text", req.getOrDefault("text", Map.of("format", Map.of("type", "text"))));
        m.put("tool_choice", req.getOrDefault("tool_choice", "auto"));
        m.put("tools", req.getOrDefault("tools", List.of()));
        m.put("top_p", req.get("top_p"));
        m.put("truncation", "disabled");
        m.put("usage", usage == null ? null : usage(usage));
        m.put("user", req.get("user"));
        m.put("metadata", req.getOrDefault("metadata", Map.of()));
        return m;
    }

    // ── streaming ────────────────────────────────────────────────────

    /** Chunks as typed Responses events, each with a {@code sequence_number}; no {@code [DONE]} terminator. */
    static Flux<ServerSentEvent<String>> sse(Flux<LlmStreamChunk> chunks, Map<String, Object> req, String requestedModel,
            String respId, Saver saver) {
        long created = System.currentTimeMillis() / 1000;
        String msgId = newId("msg_");
        int[] seq = {0};
        String[] model = {requestedModel};
        StringBuilder text = new StringBuilder();
        List<LlmToolCall> calls = new ArrayList<>();
        boolean[] started = {false};

        Flux<ServerSentEvent<String>> head = Flux.defer(() -> Flux.just(
                ev(seq, "response.created", Map.of("response", response(req, respId, model[0], created, "in_progress", null, List.of(), null))),
                ev(seq, "response.in_progress", Map.of("response", response(req, respId, model[0], created, "in_progress", null, List.of(), null)))));

        Flux<ServerSentEvent<String>> body = chunks.concatMap(c -> {
            if (c.getModel() != null) {
                model[0] = c.getModel();
            }
            List<ServerSentEvent<String>> out = new ArrayList<>();
            String d = c.getDeltaContent();
            if (d != null && !d.isEmpty()) {
                if (!started[0]) {
                    started[0] = true;
                    out.add(ev(seq, "response.output_item.added", Map.of("output_index", 0, "item", messageItem(msgId, "", "in_progress"))));
                    out.add(ev(seq, "response.content_part.added", fields("item_id", msgId, "output_index", 0, "content_index", 0,
                            "part", textPart(""))));
                }
                text.append(d);
                out.add(ev(seq, "response.output_text.delta", fields("item_id", msgId, "output_index", 0, "content_index", 0, "delta", d)));
            }
            if (c.getToolCalls() != null) {
                calls.addAll(c.getToolCalls());
            }
            if (c.isFinished()) {
                int idx = 0;
                List<Map<String, Object>> output = new ArrayList<>();
                if (started[0]) {
                    String full = text.toString();
                    out.add(ev(seq, "response.output_text.done", fields("item_id", msgId, "output_index", 0, "content_index", 0, "text", full)));
                    out.add(ev(seq, "response.content_part.done", fields("item_id", msgId, "output_index", 0, "content_index", 0, "part", textPart(full))));
                    Map<String, Object> item = messageItem(msgId, full, "completed");
                    out.add(ev(seq, "response.output_item.done", Map.of("output_index", 0, "item", item)));
                    output.add(item);
                    idx = 1;
                }
                for (LlmToolCall t : calls) {
                    String fcId = newId("fc_");
                    Map<String, Object> pending = functionCallItem(fcId, new LlmToolCall(t.id(), t.name(), ""), "in_progress");
                    out.add(ev(seq, "response.output_item.added", Map.of("output_index", idx, "item", pending)));
                    out.add(ev(seq, "response.function_call_arguments.delta", fields("item_id", fcId, "output_index", idx, "delta", t.arguments())));
                    out.add(ev(seq, "response.function_call_arguments.done", fields("item_id", fcId, "output_index", idx, "arguments", t.arguments())));
                    Map<String, Object> item = functionCallItem(fcId, t, "completed");
                    out.add(ev(seq, "response.output_item.done", Map.of("output_index", idx, "item", item)));
                    output.add(item);
                    idx++;
                }
                if (output.isEmpty()) {
                    output.add(messageItem(msgId, "", "completed"));
                }
                Map<String, Object> done = response(req, respId, model[0], created, "completed", null, output, c.getUsage());
                saver.save(done, answerOf(output));
                out.add(ev(seq, "response.completed", Map.of("response", done)));
            }
            return Flux.fromIterable(out);
        });
        return head.concatWith(body).onErrorResume(e -> {
            LlmErrorCode code = e instanceof LlmException le ? le.getErrorCode() : LlmErrorCode.LLM_INTERNAL_ERROR;
            return Flux.just(ev(seq, "error", fields("code", OpenAiErrors.codeOf(code), "message", String.valueOf(e.getMessage()), "param", null)));
        });
    }

    private static Map<String, Object> fields(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static ServerSentEvent<String> ev(int[] seq, String type, Map<String, Object> payload) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.putAll(payload);
        m.put("sequence_number", seq[0]++);
        try {
            return ServerSentEvent.<String>builder(MAPPER.writeValueAsString(m)).event(type).build();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
