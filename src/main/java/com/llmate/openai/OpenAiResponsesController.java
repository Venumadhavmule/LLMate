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
 * items. {@code background:true} runs the call on this instance and is polled with GET (cancel disposes it). Not supported (400): {@code store}-backed features ({@code previous_response_id}, {@code conversation}),
 * and built-in tools (only {@code function} tools are bridged).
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
        if (hasMcp(body)) {
            if (Boolean.TRUE.equals(body.get("background")) || hasFileSearch(body)) {
                throw new OpenAiController.OpenAiBadRequest("'mcp' tools are not supported with 'background' or 'file_search'",
                        "tools", "unsupported_parameter");
            }
            if (mcp == null) {
                throw new OpenAiController.OpenAiBadRequest("'mcp' tools need llmate.mcp.servers", "tools", "unsupported_parameter");
            }
            return Mono.fromCallable(() -> asStream(mcpLoop(body, chatBody, headers, respId, saver), stream))
                    .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
        }
        if (hasFileSearch(body)) {
            if (Boolean.TRUE.equals(body.get("background"))) {
                throw new OpenAiController.OpenAiBadRequest("'file_search' is not supported with 'background'",
                        "tools", "unsupported_parameter");
            }
            if (rag == null) {
                throw new OpenAiController.OpenAiBadRequest("'file_search' needs the RAG service (llmate.rag.enabled=true)",
                        "tools", "unsupported_parameter");
            }
            return Mono.fromCallable(() -> asStream(fileSearch(body, chatBody, req, headers, respId, saver), stream))
                    .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
        }
        if (Boolean.TRUE.equals(body.get("background"))) {
            long now = System.currentTimeMillis() / 1000;
            Map<String, Object> queued = response(body, respId, null, now, "queued", null, List.of(), null);
            queued.put("background", true);
            store.save(respId, new ResponseStore.Entry(queued, inputs, List.of()));
            running.put(respId, Mono.fromCallable(() -> gateway.chat(req))
                    .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                    .doFinally(sig -> running.remove(respId))
                    .subscribe(r -> finishBackground(body, respId, r, saver, now),
                            err -> failBackground(body, respId, err, inputs, now)));
            return Mono.just(ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).<Object>body(queued));
        }
        if (!stream) {
            return Mono.fromCallable(() -> {
                LlmChatResponse r = gateway.chat(req);
                boolean cut = r.getChoices() != null && !r.getChoices().isEmpty() && r.getChoices().get(0).getFinishReason() != null
                        && Set.of("length", "max_tokens").contains(r.getChoices().get(0).getFinishReason().toLowerCase(Locale.ROOT));
                List<Map<String, Object>> output = outputOf(r, customToolNames(body));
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

    /**
     * Emulated {@code file_search} (LiteLLM {@code emulated_handler}): call 1 with a function tool, run the RAG search for
     * each call, call 2 without tools; output = {@code file_search_call} + message with {@code file_citation} annotations.
     * All {@code vector_store_ids} map to the one RAG store.
     */
    @SuppressWarnings("unchecked")
    private ResponseEntity<Object> fileSearch(Map<String, Object> body, Map<String, Object> chatBody, LlmChatRequest req,
            Map<String, String> headers, String respId, Saver saver) {
        LlmChatResponse first = gateway.chat(req);
        LlmMessage m1 = first.getChoices() == null || first.getChoices().isEmpty() ? null : first.getChoices().get(0).getMessage();
        List<LlmToolCall> fsCalls = m1 == null || !m1.hasToolCalls() ? List.of()
                : m1.getToolCalls().stream().filter(c -> FILE_SEARCH_FN.equals(c.name())).toList();
        String fallbackQuery = body.get("input") instanceof String s ? s : "";
        boolean withResults = body.get("include") instanceof List<?> inc && inc.contains("file_search_call.results");
        LlmChatResponse last = first;
        List<String> queries = new ArrayList<>();
        List<com.llmate.rag.LlmRagService.Hit> hits = new ArrayList<>();
        if (fsCalls.isEmpty()) {
            queries.add(fallbackQuery);
        } else {
            Map<String, Object> chat2 = new LinkedHashMap<>(chatBody);
            chat2.remove("tools");
            chat2.remove("tool_choice");
            List<Map<String, Object>> messages = new ArrayList<>((List<Map<String, Object>>) chatBody.get("messages"));
            for (LlmToolCall c : fsCalls) {
                List<String> qs = new ArrayList<>();
                try {
                    Map<String, Object> args = MAPPER.readValue(c.arguments() == null ? "{}" : c.arguments(), Map.class);
                    if (args.get("queries") instanceof List<?> l) {
                        l.forEach(q -> qs.add(String.valueOf(q)));
                    } else if (args.get("queries") != null) {
                        qs.add(String.valueOf(args.get("queries")));
                    } else if (args.get("query") != null) {
                        qs.add(String.valueOf(args.get("query")));
                    }
                } catch (Exception e) {
                    // malformed arguments: fall back to the input text
                }
                if (qs.isEmpty()) {
                    qs.add(fallbackQuery);
                }
                List<com.llmate.rag.LlmRagService.Hit> callHits = new ArrayList<>();
                qs.forEach(q -> callHits.addAll(rag.search(q)));
                queries.addAll(qs);
                hits.addAll(callHits);
                Map<String, Object> call = new LinkedHashMap<>();
                call.put("type", "function_call");
                call.put("call_id", c.id());
                call.put("name", c.name());
                call.put("arguments", c.arguments());
                addItem(messages, call);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("type", "function_call_output");
                out.put("call_id", c.id());
                out.put("output", searchOutput(callHits));
                addItem(messages, out);
            }
            chat2.put("messages", messages);
            last = gateway.chat(OpenAiController.toChatRequest(chat2, headers));
        }
        String text = last.getChoices() == null || last.getChoices().isEmpty() || last.getChoices().get(0).getMessage() == null
                || last.getChoices().get(0).getMessage().getContent() == null ? ""
                : last.getChoices().get(0).getMessage().getContent();
        List<Map<String, Object>> annotations = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        for (var h : hits) {
            if (seen.add(h.chunk().documentId())) {
                Map<String, Object> a = new LinkedHashMap<>();
                a.put("type", "file_citation");
                a.put("index", text.length());
                a.put("file_id", h.chunk().documentId());
                a.put("filename", h.chunk().title() == null ? "" : h.chunk().title());
                annotations.add(a);
            }
        }
        Map<String, Object> fs = new LinkedHashMap<>();
        fs.put("id", newId("fs_"));
        fs.put("type", "file_search_call");
        fs.put("status", "completed");
        fs.put("queries", queries);
        fs.put("results", withResults ? hits.stream().map(h -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("file_id", h.chunk().documentId());
            r.put("filename", h.chunk().title() == null ? "" : h.chunk().title());
            r.put("score", h.score());
            r.put("text", h.chunk().content());
            return r;
        }).toList() : null);
        Map<String, Object> msg = messageItem(newId("msg_"), text, "completed");
        ((Map<String, Object>) ((List<Object>) msg.get("content")).get(0)).put("annotations", annotations);
        List<Map<String, Object>> output = List.of(fs, msg);
        Map<String, Object> resp = response(body, respId, last.getModel(), seconds(last), "completed", null, output, last.getUsage());
        saver.save(resp, answerOf(output));
        return OpenAiController.withRateLimit(ResponseEntity.ok(), gateway, last.getServedBy())
                .contentType(MediaType.APPLICATION_JSON).<Object>body(resp);
    }

    private record McpBinding(com.llmate.mcp.McpClient client, String tool, String label) {
    }

    /**
     * Gateway-executed {@code mcp} tools (LiteLLM {@code litellm_proxy_mcp_handler}): the tools of the selected servers are offered
     * as functions {@code <server>__<tool>}; calls to them are run here and fed back until the model answers (at most
     * {@code llmate.mcp.max-rounds} model calls). Output: {@code mcp_list_tools} per server, {@code mcp_call} per call, then the
     * answer. Only {@code require_approval:"never"} is accepted. Usage is that of the last model call.
     */
    @SuppressWarnings("unchecked")
    private ResponseEntity<Object> mcpLoop(Map<String, Object> body, Map<String, Object> chatBody, Map<String, String> headers,
            String respId, Saver saver) {
        List<Map<String, Object>> output = new ArrayList<>();
        Map<String, McpBinding> bindings = new LinkedHashMap<>();
        List<Map<String, Object>> fnTools = new ArrayList<>();
        if (chatBody.get("tools") instanceof List<?> l) {
            l.forEach(t -> fnTools.add((Map<String, Object>) t));
        }
        for (Object o : (List<?>) body.get("tools")) {
            Map<String, Object> t = (Map<String, Object>) o;
            if (!"mcp".equals(t.get("type"))) {
                continue;
            }
            Object ra = t.get("require_approval");
            if (!"never".equals(ra) && !(ra instanceof Map<?, ?> rm && rm.containsKey("never") && rm.size() == 1)) {
                throw new OpenAiController.OpenAiBadRequest("mcp tools run in the gateway only with require_approval 'never'",
                        "tools", "unsupported_value");
            }
            String url = String.valueOf(t.get("server_url"));
            List<com.llmate.mcp.McpClient> targets = new ArrayList<>();
            if (url.equals("llmate_mcp")) {
                targets.addAll(mcp.servers().values());
            } else if (url.startsWith("llmate_mcp/") && mcp.servers().containsKey(url.substring("llmate_mcp/".length()))) {
                targets.add(mcp.servers().get(url.substring("llmate_mcp/".length())));
            } else {
                throw new OpenAiController.OpenAiBadRequest("mcp server_url must be 'llmate_mcp' or 'llmate_mcp/<name>' of a configured server",
                        "tools", "invalid_value");
            }
            Object at = t.get("allowed_tools");
            if (at instanceof Map<?, ?> am) {
                at = am.get("tool_names");
            }
            Set<String> allowed = at instanceof List<?> al ? new java.util.HashSet<>(al.stream().map(String::valueOf).toList()) : null;
            for (var client : targets) {
                String label = t.get("server_label") instanceof String s && targets.size() == 1 ? s : client.name();
                List<Map<String, Object>> listed = new ArrayList<>();
                for (var tool : client.listTools()) {
                    if (allowed != null && !allowed.contains(tool.name())) {
                        continue;
                    }
                    String fn = client.name() + "__" + tool.name();
                    bindings.put(fn, new McpBinding(client, tool.name(), label));
                    Map<String, Object> f = new LinkedHashMap<>();
                    f.put("name", fn);
                    if (tool.description() != null) {
                        f.put("description", tool.description());
                    }
                    f.put("parameters", tool.inputSchema());
                    fnTools.add(Map.of("type", "function", "function", f));
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("name", tool.name());
                    d.put("description", tool.description());
                    d.put("input_schema", tool.inputSchema());
                    listed.add(d);
                }
                Map<String, Object> li = new LinkedHashMap<>();
                li.put("id", newId("mcpl_"));
                li.put("type", "mcp_list_tools");
                li.put("server_label", label);
                li.put("tools", listed);
                output.add(li);
            }
        }
        Map<String, Object> chat = new LinkedHashMap<>(chatBody);
        chat.put("tools", fnTools);
        List<Map<String, Object>> messages = new ArrayList<>((List<Map<String, Object>>) chatBody.get("messages"));
        LlmChatResponse r = null;
        int max = Math.max(1, mcp.maxRounds());
        for (int round = 1; round <= max; round++) {
            chat.put("messages", messages);
            if (round == max) {
                chat.remove("tools");
                chat.remove("tool_choice");
            }
            r = gateway.chat(OpenAiController.toChatRequest(chat, headers));
            LlmMessage m = r.getChoices() == null || r.getChoices().isEmpty() ? null : r.getChoices().get(0).getMessage();
            List<LlmToolCall> calls = m == null || !m.hasToolCalls() ? List.of() : m.getToolCalls();
            if (calls.isEmpty() || calls.stream().anyMatch(c -> !bindings.containsKey(c.name()))) {
                List<LlmToolCall> own = calls.stream().filter(c -> !bindings.containsKey(c.name())).toList();
                output.addAll(items(m == null || m.getContent() == null ? "" : m.getContent(), own, customToolNames(body)));
                break;
            }
            for (LlmToolCall c : calls) {
                McpBinding b = bindings.get(c.name());
                String text;
                String error = null;
                try {
                    Map<String, Object> args = c.arguments() == null || c.arguments().isBlank() ? Map.of()
                            : MAPPER.readValue(c.arguments(), Map.class);
                    var res = b.client().callTool(b.tool(), args);
                    text = res.text();
                    if (res.error()) {
                        error = text;
                    }
                } catch (Exception e) {
                    error = String.valueOf(e.getMessage());
                    text = "Error: " + error;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", newId("mcp_"));
                item.put("type", "mcp_call");
                item.put("server_label", b.label());
                item.put("name", b.tool());
                item.put("arguments", c.arguments() == null ? "{}" : c.arguments());
                item.put("output", error == null ? text : null);
                item.put("error", error);
                output.add(item);
                Map<String, Object> fc = new LinkedHashMap<>();
                fc.put("type", "function_call");
                fc.put("call_id", c.id());
                fc.put("name", c.name());
                fc.put("arguments", c.arguments());
                addItem(messages, fc);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("type", "function_call_output");
                out.put("call_id", c.id());
                out.put("output", text);
                addItem(messages, out);
            }
        }
        Map<String, Object> resp = response(body, respId, r.getModel(), seconds(r), "completed", null, output, r.getUsage());
        saver.save(resp, answerOf(output));
        return OpenAiController.withRateLimit(ResponseEntity.ok(), gateway, r.getServedBy())
                .contentType(MediaType.APPLICATION_JSON).<Object>body(resp);
    }

    private static String searchOutput(List<com.llmate.rag.LlmRagService.Hit> hits) {
        if (hits.isEmpty()) {
            return "No results found in the vector store.";
        }
        StringBuilder sb = new StringBuilder();
        int i = 1;
        for (var h : hits) {
            if (i > 1) {
                sb.append("\n\n");
            }
            sb.append("[Result ").append(i++).append(" | ").append(h.chunk().title()).append(" | file_id=")
                    .append(h.chunk().documentId()).append(" | score=").append(h.score()).append("]\n")
                    .append(h.chunk().content());
        }
        return sb.toString();
    }

    /** Background responses being computed on this instance, by id (cancel disposes the call). */
    private final Map<String, reactor.core.Disposable> running = new java.util.concurrent.ConcurrentHashMap<>();

    private void finishBackground(Map<String, Object> body, String respId, LlmChatResponse r, Saver saver, long created) {
        boolean cancelled = store.load(respId).map(e -> "cancelled".equals(e.response().get("status"))).orElse(true);
        if (cancelled) {
            return;
        }
        boolean cut = r.getChoices() != null && !r.getChoices().isEmpty() && r.getChoices().get(0).getFinishReason() != null
                && Set.of("length", "max_tokens").contains(r.getChoices().get(0).getFinishReason().toLowerCase(Locale.ROOT));
        List<Map<String, Object>> output = outputOf(r, customToolNames(body));
        Map<String, Object> resp = response(body, respId, r.getModel(), created,
                cut ? "incomplete" : "completed", cut ? "max_output_tokens" : null, output, r.getUsage());
        resp.put("background", true);
        saver.save(resp, answerOf(output));
    }

    private void failBackground(Map<String, Object> body, String respId, Throwable err, List<Map<String, Object>> inputs, long created) {
        boolean cancelled = store.load(respId).map(e -> "cancelled".equals(e.response().get("status"))).orElse(true);
        if (cancelled) {
            return;
        }
        Map<String, Object> resp = response(body, respId, null, created, "failed", null, List.of(), null);
        resp.put("background", true);
        resp.put("error", Map.of("code", "server_error", "message", String.valueOf(err.getMessage())));
        store.save(respId, new ResponseStore.Entry(resp, inputs, List.of()));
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
        ResponseStore.Entry e = entry(id);
        if (!Boolean.TRUE.equals(e.response().get("background"))) {
            throw new OpenAiController.OpenAiBadRequest("Only responses created with the background parameter set to true can be cancelled.",
                    null, "invalid_request_error");
        }
        String status = String.valueOf(e.response().get("status"));
        if (!"queued".equals(status) && !"in_progress".equals(status)) {
            return e.response();
        }
        reactor.core.Disposable d = running.remove(id);
        if (d != null) {
            d.dispose();
        }
        Map<String, Object> resp = new LinkedHashMap<>(e.response());
        resp.put("status", "cancelled");
        store.save(id, new ResponseStore.Entry(resp, e.inputItems(), e.history()));
        return resp;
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
            } else if ("custom_tool_call".equals(it.get("type"))) {
                calls.add(new LlmToolCall((String) it.get("call_id"), (String) it.get("name"), wrapCustomInput(it.get("input"))));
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
                    m.put("id", newId(switch (type) {
                        case "message" -> "msg_";
                        case "function_call" -> "fc_";
                        case "custom_tool_call" -> "ctc_";
                        case "custom_tool_call_output" -> "ctco_";
                        default -> "fco_";
                    }));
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

    static final String FILE_SEARCH_FN = "llmate_file_search";

    /** Function tool standing in for {@code file_search} (LiteLLM's emulation: one function, queries array). */
    private static final Map<String, Object> FILE_SEARCH_TOOL = Map.of("type", "function", "function", Map.of(
            "name", FILE_SEARCH_FN,
            "description", "Search the knowledge base for information relevant to the query. Use this whenever you need to"
                    + " look up specific facts, documents, or content. You can provide multiple queries.",
            "parameters", Map.of("type", "object",
                    "properties", Map.of("queries", Map.of("type", "array", "items", Map.of("type", "string"),
                            "description", "One or more search queries.")),
                    "required", List.of("queries"))));

    static boolean hasFileSearch(Map<String, Object> body) {
        return body.get("tools") instanceof List<?> l && l.stream().anyMatch(t -> t instanceof Map<?, ?> m && "file_search".equals(m.get("type")));
    }

    private com.llmate.rag.LlmRagService rag;
    private com.llmate.mcp.McpRegistry mcp;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMcp(com.llmate.mcp.McpRegistry mcp) {
        this.mcp = mcp;
    }

    static boolean hasMcp(Map<String, Object> body) {
        return body.get("tools") instanceof List<?> l && l.stream().anyMatch(t -> t instanceof Map<?, ?> m && "mcp".equals(m.get("type")));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRag(com.llmate.rag.LlmRagService rag) {
        this.rag = rag;
    }

    /** Responses request body to a chat-completions body (OpenAI shape), consumed by {@code toChatRequest}. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> toChatBody(Map<String, Object> b, List<Map<String, Object>> history) {
        if (b.get("previous_response_id") != null && b.get("conversation") != null) {
            throw new OpenAiController.OpenAiBadRequest("use either 'previous_response_id' or 'conversation'", "conversation", null);
        }
        if (Boolean.TRUE.equals(b.get("background")) && Boolean.FALSE.equals(b.get("store"))) {
            throw new OpenAiController.OpenAiBadRequest("'background' requires 'store' to be true", "background", null);
        }
        if (Boolean.TRUE.equals(b.get("background")) && Boolean.TRUE.equals(b.get("stream"))) {
            throw new OpenAiController.OpenAiBadRequest("'background' with 'stream' is not supported", "background", "unsupported_parameter");
        }
        Map<String, Object> c = new LinkedHashMap<>();
        for (String k : List.of("model", "temperature", "top_p", "user", "seed", "x_llmate", "stream")) {
            if (b.get(k) != null) {
                c.put(k, b.get(k));
            }
        }
        for (String k : List.of("parallel_tool_calls", "service_tier", "top_logprobs", "prompt_cache_key",
                "prompt_cache_retention", "safety_identifier", "metadata")) {
            if (b.get(k) != null) {
                c.put(k, b.get(k));
            }
        }
        if (b.get("prompt") != null) {
            throw new OpenAiController.OpenAiBadRequest("stored 'prompt' templates are not supported", "prompt", "unsupported_parameter");
        }
        if (b.get("include") instanceof List<?> inc) {
            for (Object o : inc) {
                if (!"file_search_call.results".equals(o) || !hasFileSearch(b)) {
                    throw new OpenAiController.OpenAiBadRequest("'include' value '" + o + "' is not supported", "include", "unsupported_parameter");
                }
            }
        }
        if ("auto".equals(b.get("truncation"))) {
            throw new OpenAiController.OpenAiBadRequest("truncation 'auto' is not supported", "truncation", "unsupported_parameter");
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
            boolean fsAdded = false;
            for (Object t : tools) {
                Map<String, Object> tm = (Map<String, Object>) t;
                if ("mcp".equals(tm.get("type"))) {
                    continue; // resolved by the gateway (mcpLoop)
                }
                if ("file_search".equals(tm.get("type"))) {
                    if (!fsAdded) {
                        out.add(FILE_SEARCH_TOOL);
                        fsAdded = true;
                    }
                    continue;
                }
                if ("web_search".equals(tm.get("type")) || "web_search_preview".equals(tm.get("type"))) {
                    // LiteLLM: the tool becomes the chat param web_search_options (search_context_size, user_location)
                    Map<String, Object> wso = new LinkedHashMap<>();
                    for (String k : List.of("search_context_size", "user_location")) {
                        if (tm.get(k) != null) {
                            wso.put(k, tm.get(k));
                        }
                    }
                    c.put("web_search_options", wso);
                    continue;
                }
                if ("custom".equals(tm.get("type"))) {
                    out.add(customAsFunction(tm));
                    continue;
                }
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
            if (!out.isEmpty()) {
                c.put("tools", out);
            }
        }
        Object tc = b.get("tool_choice");
        if (tc instanceof Map<?, ?> m && ("function".equals(m.get("type")) || "custom".equals(m.get("type"))) && m.get("name") != null) {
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
            case "function_call", "custom_tool_call" -> {
                Map<String, Object> fn = new LinkedHashMap<>();
                fn.put("name", item.get("name"));
                fn.put("arguments", "custom_tool_call".equals(type) ? wrapCustomInput(item.get("input"))
                        : item.get("arguments") == null ? "{}" : item.get("arguments"));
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
            case "function_call_output", "custom_tool_call_output" -> {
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

    /**
     * A Responses {@code input_file} part as a chat {@code file} object (LiteLLM {@code _responses_file_part}):
     * {@code file_data}, {@code filename}, {@code file_id} (else {@code file_url}) and {@code format}, read from the
     * part or its nested {@code file} object.
     */
    static Map<String, Object> filePart(Map<?, ?> p) {
        Map<String, Object> fields = new java.util.LinkedHashMap<>();
        if (p.get("file") instanceof Map<?, ?> nested) {
            nested.forEach((k, v) -> fields.put(String.valueOf(k), v));
        }
        p.forEach((k, v) -> {
            if (!"file".equals(k) && v != null) {
                fields.put(String.valueOf(k), v);
            }
        });
        Map<String, Object> file = new java.util.LinkedHashMap<>();
        for (String k : List.of("file_data", "filename")) {
            if (fields.get(k) instanceof String v && !v.isEmpty()) {
                file.put(k, v);
            }
        }
        Object id = fields.get("file_id") instanceof String v && !v.isEmpty() ? v : fields.get("file_url");
        if (id instanceof String v && !v.isEmpty()) {
            file.put("file_id", v);
        }
        Object format = fields.get("format") != null ? fields.get("format")
                : fields.get("mime_type") != null ? fields.get("mime_type") : fields.get("content_type");
        if (format != null) {
            file.put("format", format);
        }
        if (!file.containsKey("file_data") && !file.containsKey("file_id")) {
            throw new OpenAiController.OpenAiBadRequest("input_file needs file_data, file_id or file_url", "input",
                    "missing_required_parameter");
        }
        return file;
    }

    /** Responses content (string or {@code input_text|output_text|input_image|input_file|input_audio} parts) as chat content. */
    static Object partsOf(Object content) {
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
            } else if ("input_file".equals(t)) {
                out.add(Map.of("type", "file", "file", filePart(p)));
            } else if ("input_audio".equals(t)) {
                if (!(p.get("input_audio") instanceof Map<?, ?> a) || a.get("data") == null) {
                    throw new OpenAiController.OpenAiBadRequest("input_audio needs input_audio.data", "input",
                            "missing_required_parameter");
                }
                out.add(Map.of("type", "input_audio", "input_audio", a));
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
    private static List<Map<String, Object>> outputOf(LlmChatResponse r, Set<String> custom) {
        String text = "";
        List<LlmToolCall> calls = List.of();
        if (r.getChoices() != null && !r.getChoices().isEmpty() && r.getChoices().get(0).getMessage() != null) {
            LlmMessage m = r.getChoices().get(0).getMessage();
            text = m.getContent() == null ? "" : m.getContent();
            calls = m.hasToolCalls() ? m.getToolCalls() : List.of();
        }
        return items(text, calls, custom);
    }

    private static List<Map<String, Object>> items(String text, List<LlmToolCall> calls, Set<String> custom) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!text.isEmpty() || calls.isEmpty()) {
            out.add(messageItem(newId("msg_"), text, "completed"));
        }
        for (LlmToolCall t : calls) {
            out.add(toolCallItem(t, "completed", custom));
        }
        return out;
    }

    // ── custom (freeform) tools, LiteLLM responses/litellm_completion_transformation/custom_tools.py ──

    /** Names of the request's {@code custom} tools: their calls come back as {@code custom_tool_call} items. */
    static Set<String> customToolNames(Map<String, Object> body) {
        Set<String> out = new java.util.HashSet<>();
        if (body.get("tools") instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> t && "custom".equals(t.get("type")) && t.get("name") instanceof String n && !n.isEmpty()) {
                    out.add(n);
                }
            }
        }
        return out;
    }

    /**
     * LiteLLM {@code convert_custom_tool_to_function_tool}: a function tool with one string parameter {@code content};
     * the grammar of {@code format} is appended to the description.
     */
    static Map<String, Object> customAsFunction(Map<String, Object> tool) {
        String name = tool.get("name") instanceof String s ? s : "";
        String description = tool.get("description") instanceof String s ? s : "";
        if (tool.get("format") instanceof Map<?, ?> f && f.get("definition") instanceof String def && !def.isEmpty()) {
            description += "\n\nFormat:\n```" + (f.get("syntax") instanceof String syn ? syn : "") + "\n" + def + "\n```";
        }
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("name", name);
        fn.put("description", description);
        fn.put("parameters", Map.of("type", "object",
                "properties", Map.of("content", Map.of("type", "string", "description", "The " + name + " content following the specified format")),
                "required", List.of("content")));
        return Map.of("type", "function", "function", fn);
    }

    /** LiteLLM: a {@code custom_tool_call} input replayed as function arguments {@code {"content": input}}. */
    private static String wrapCustomInput(Object input) {
        String s = input == null ? "" : input.toString();
        if (s.isEmpty()) {
            return "";
        }
        try {
            return MAPPER.writeValueAsString(Map.of("content", s));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** LiteLLM {@code unwrap_custom_tool_arguments}: the {@code content} string, else the arguments unchanged. */
    static String unwrapCustomArguments(String arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return "";
        }
        try {
            if (MAPPER.readValue(arguments, Object.class) instanceof Map<?, ?> m && m.containsKey("content")) {
                return String.valueOf(m.get("content"));
            }
        } catch (Exception e) {
            // not JSON: returned as is
        }
        return arguments;
    }

    /** LiteLLM {@code build_tool_call_item_kwargs}: a {@code custom_tool_call} for a custom tool, else a {@code function_call}. */
    private static Map<String, Object> toolCallItem(LlmToolCall t, String status, Set<String> custom) {
        if (!custom.contains(t.name())) {
            return functionCallItem(newId("fc_"), t, status);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", newId("ctc_"));
        m.put("type", "custom_tool_call");
        m.put("status", status);
        m.put("call_id", t.id());
        m.put("name", t.name());
        m.put("input", "completed".equals(status) ? unwrapCustomArguments(t.arguments()) : "");
        return m;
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

    /**
     * Gateway-run tool loops (mcp, file_search) are blocking: with {@code stream} the finished response is replayed as typed events
     * (LiteLLM streams the final model call live; here the events come once the loop is over).
     */
    @SuppressWarnings("unchecked")
    private static ResponseEntity<Object> asStream(ResponseEntity<Object> done, boolean stream) {
        if (!stream) {
            return done;
        }
        Map<String, Object> resp = (Map<String, Object>) done.getBody();
        return ResponseEntity.ok().headers(done.getHeaders()).contentType(MediaType.TEXT_EVENT_STREAM).<Object>body(replay(resp));
    }

    @SuppressWarnings("unchecked")
    static Flux<ServerSentEvent<String>> replay(Map<String, Object> resp) {
        int[] seq = {0};
        List<ServerSentEvent<String>> out = new ArrayList<>();
        Map<String, Object> started = new LinkedHashMap<>(resp);
        started.put("status", "in_progress");
        started.put("output", List.of());
        started.put("usage", null);
        out.add(ev(seq, "response.created", Map.of("response", started)));
        out.add(ev(seq, "response.in_progress", Map.of("response", started)));
        List<Map<String, Object>> output = (List<Map<String, Object>>) resp.get("output");
        int idx = 0;
        for (Map<String, Object> item : output) {
            String type = String.valueOf(item.get("type"));
            String id = String.valueOf(item.get("id"));
            Map<String, Object> pending = new LinkedHashMap<>(item);
            switch (type) {
                case "message" -> {
                    pending.put("status", "in_progress");
                    pending.put("content", List.of());
                    out.add(ev(seq, "response.output_item.added", fields("output_index", idx, "item", pending)));
                    int ci = 0;
                    for (Map<String, Object> part : (List<Map<String, Object>>) item.get("content")) {
                        String text = String.valueOf(part.get("text"));
                        out.add(ev(seq, "response.content_part.added", fields("item_id", id, "output_index", idx, "content_index", ci,
                                "part", textPart(""))));
                        out.add(ev(seq, "response.output_text.delta", fields("item_id", id, "output_index", idx, "content_index", ci, "delta", text)));
                        out.add(ev(seq, "response.output_text.done", fields("item_id", id, "output_index", idx, "content_index", ci, "text", text)));
                        out.add(ev(seq, "response.content_part.done", fields("item_id", id, "output_index", idx, "content_index", ci, "part", part)));
                        ci++;
                    }
                }
                case "function_call" -> {
                    pending.put("status", "in_progress");
                    pending.put("arguments", "");
                    out.add(ev(seq, "response.output_item.added", fields("output_index", idx, "item", pending)));
                    out.add(ev(seq, "response.function_call_arguments.delta", fields("item_id", id, "output_index", idx, "delta", item.get("arguments"))));
                    out.add(ev(seq, "response.function_call_arguments.done", fields("item_id", id, "output_index", idx, "arguments", item.get("arguments"))));
                }
                case "mcp_call" -> {
                    pending.put("status", "in_progress");
                    pending.put("arguments", "");
                    pending.put("output", null);
                    pending.put("error", null);
                    out.add(ev(seq, "response.output_item.added", fields("output_index", idx, "item", pending)));
                    out.add(ev(seq, "response.mcp_call_arguments.delta", fields("item_id", id, "output_index", idx, "delta", item.get("arguments"))));
                    out.add(ev(seq, "response.mcp_call_arguments.done", fields("item_id", id, "output_index", idx, "arguments", item.get("arguments"))));
                    out.add(ev(seq, item.get("error") == null ? "response.mcp_call.completed" : "response.mcp_call.failed",
                            fields("item_id", id, "output_index", idx)));
                }
                case "mcp_list_tools" -> {
                    pending.put("tools", List.of());
                    out.add(ev(seq, "response.output_item.added", fields("output_index", idx, "item", pending)));
                    out.add(ev(seq, "response.mcp_list_tools.in_progress", fields("item_id", id, "output_index", idx)));
                    out.add(ev(seq, "response.mcp_list_tools.completed", fields("item_id", id, "output_index", idx)));
                }
                case "file_search_call" -> {
                    pending.put("status", "in_progress");
                    out.add(ev(seq, "response.output_item.added", fields("output_index", idx, "item", pending)));
                    out.add(ev(seq, "response.file_search_call.in_progress", fields("item_id", id, "output_index", idx)));
                    out.add(ev(seq, "response.file_search_call.searching", fields("item_id", id, "output_index", idx)));
                    out.add(ev(seq, "response.file_search_call.completed", fields("item_id", id, "output_index", idx)));
                }
                default -> out.add(ev(seq, "response.output_item.added", fields("output_index", idx, "item", pending)));
            }
            out.add(ev(seq, "response.output_item.done", fields("output_index", idx, "item", item)));
            idx++;
        }
        out.add(ev(seq, "response.completed", Map.of("response", resp)));
        return Flux.fromIterable(out);
    }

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
        Set<String> custom = customToolNames(req);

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
                    if (custom.contains(t.name())) {
                        Map<String, Object> item = toolCallItem(t, "completed", custom);
                        Map<String, Object> pending = new LinkedHashMap<>(item);
                        pending.put("status", "in_progress");
                        pending.put("input", "");
                        Object id = item.get("id");
                        out.add(ev(seq, "response.output_item.added", Map.of("output_index", idx, "item", pending)));
                        out.add(ev(seq, "response.custom_tool_call_input.delta", fields("item_id", id, "output_index", idx, "delta", item.get("input"))));
                        out.add(ev(seq, "response.custom_tool_call_input.done", fields("item_id", id, "output_index", idx, "input", item.get("input"))));
                        out.add(ev(seq, "response.output_item.done", Map.of("output_index", idx, "item", item)));
                        output.add(item);
                        idx++;
                        continue;
                    }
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
