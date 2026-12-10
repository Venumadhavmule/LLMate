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
 * Legacy {@code POST /v1/completions}: the prompt becomes one user message sent through the chat path (as LiteLLM's
 * {@code text_completion} does). One choice per prompt of an array; {@code n > 1}, {@code best_of > 1} and {@code suffix}
 * are refused. {@code echo} prepends the prompt to the text.
 */
@RestController
@RequestMapping("/v1")
public class OpenAiCompletionsController {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final LlmGateway gateway;

    public OpenAiCompletionsController(LlmGateway gateway) {
        this.gateway = gateway;
    }

    @PostMapping("/completions")
    public Mono<ResponseEntity<Object>> completions(@RequestBody Map<String, Object> body, @RequestHeader Map<String, String> headers) {
        for (String k : List.of("n", "best_of")) {
            if (body.get(k) instanceof Number n && n.intValue() > 1) {
                throw new OpenAiController.OpenAiBadRequest("'" + k + "' > 1 is not supported", k, "unsupported_parameter");
            }
        }
        if (body.get("suffix") != null) {
            throw new OpenAiController.OpenAiBadRequest("'suffix' is not supported", "suffix", "unsupported_parameter");
        }
        List<String> prompts = new ArrayList<>();
        Object p = body.get("prompt");
        if (p instanceof String s) {
            prompts.add(s);
        } else if (p instanceof List<?> l && !l.isEmpty() && l.stream().allMatch(o -> o instanceof String)) {
            l.forEach(o -> prompts.add((String) o));
        } else {
            throw new OpenAiController.OpenAiBadRequest("'prompt' must be a string or an array of strings", "prompt", "missing_required_parameter");
        }
        boolean echo = Boolean.TRUE.equals(body.get("echo"));
        boolean stream = Boolean.TRUE.equals(body.get("stream"));
        if (stream && prompts.size() > 1) {
            throw new OpenAiController.OpenAiBadRequest("streaming supports a single prompt", "prompt", "unsupported_parameter");
        }
        List<LlmChatRequest> reqs = new ArrayList<>();
        for (String prompt : prompts) {
            Map<String, Object> chat = new LinkedHashMap<>();
            for (String k : List.of("model", "temperature", "top_p", "max_tokens", "stop", "seed", "user", "x_llmate",
                    "frequency_penalty", "presence_penalty", "logit_bias", "metadata")) {
                if (body.get(k) != null) {
                    chat.put(k, body.get(k));
                }
            }
            chat.put("messages", List.of(Map.of("role", "user", "content", prompt)));
            reqs.add(OpenAiController.toChatRequest(chat, headers));
        }
        if (!stream) {
            return Mono.fromCallable(() -> {
                List<Map<String, Object>> choices = new ArrayList<>();
                long pt = 0;
                long ct = 0;
                String model = null;
                String id = null;
                String served = null;
                for (int i = 0; i < reqs.size(); i++) {
                    LlmChatResponse r = gateway.chat(reqs.get(i));
                    LlmChoice c = r.getChoices() == null || r.getChoices().isEmpty() ? null : r.getChoices().get(0);
                    String text = c == null || c.getMessage() == null || c.getMessage().getContent() == null ? "" : c.getMessage().getContent();
                    Map<String, Object> ch = new LinkedHashMap<>();
                    ch.put("text", echo ? prompts.get(i) + text : text);
                    ch.put("index", i);
                    ch.put("logprobs", null);
                    ch.put("finish_reason", c == null ? "stop" : finish(c.getFinishReason()));
                    choices.add(ch);
                    if (r.getUsage() != null) {
                        pt += r.getUsage().getPromptTokens();
                        ct += r.getUsage().getCompletionTokens();
                    }
                    model = r.getModel() != null ? r.getModel() : model;
                    id = id == null ? r.getId() : id;
                    served = r.getServedBy();
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("id", "cmpl-" + (id == null ? UUID.randomUUID().toString().replace("-", "") : id.replaceFirst("^chatcmpl-", "")));
                out.put("object", "text_completion");
                out.put("created", System.currentTimeMillis() / 1000);
                out.put("model", model != null ? model : body.get("model"));
                out.put("choices", choices);
                out.put("usage", Map.of("prompt_tokens", pt, "completion_tokens", ct, "total_tokens", pt + ct));
                return OpenAiController.withRateLimit(ResponseEntity.ok(), gateway, served)
                        .contentType(MediaType.APPLICATION_JSON).<Object>body(out);
            }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
        }
        boolean includeUsage = body.get("stream_options") instanceof Map<?, ?> so && Boolean.TRUE.equals(so.get("include_usage"));
        return gateway.chatStreamPlanAsync(reqs.get(0)).map(plan -> OpenAiController.withRateLimit(ResponseEntity.ok(), gateway, plan.primary())
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .<Object>body(sse(plan.flux(), reqs.get(0).getModel(), echo ? prompts.get(0) : null, includeUsage)));
    }

    private static String finish(String f) {
        if (f != null && Set.of("length", "max_tokens").contains(f.toLowerCase(Locale.ROOT))) {
            return "length";
        }
        return f != null && Set.of("content_filter", "safety").contains(f.toLowerCase(Locale.ROOT)) ? "content_filter" : "stop";
    }

    /** {@code text_completion} chunks, the optional usage chunk, then {@code [DONE]}. */
    static Flux<ServerSentEvent<String>> sse(Flux<LlmStreamChunk> chunks, String requestedModel, String echoPrompt, boolean includeUsage) {
        long created = System.currentTimeMillis() / 1000;
        String id = "cmpl-" + UUID.randomUUID().toString().replace("-", "");
        String[] model = {requestedModel};
        boolean[] first = {true};
        LlmUsage[] usage = {null};
        Flux<ServerSentEvent<String>> events = chunks.concatMap(c -> {
            if (c.getModel() != null) {
                model[0] = c.getModel();
            }
            String text = c.getDeltaContent() == null ? "" : c.getDeltaContent();
            if (first[0] && echoPrompt != null) {
                text = echoPrompt + text;
            }
            first[0] = false;
            if (c.isFinished()) {
                usage[0] = c.getUsage();
            }
            if (text.isEmpty() && !c.isFinished()) {
                return Flux.<ServerSentEvent<String>>empty();
            }
            return Flux.just(event(chunk(id, created, model[0], text, c.isFinished() ? "stop" : null, null)));
        });
        Flux<ServerSentEvent<String>> tail = Flux.defer(() -> {
            List<ServerSentEvent<String>> t = new ArrayList<>();
            if (includeUsage && usage[0] != null) {
                Map<String, Object> m = chunk(id, created, model[0], null, null, OpenAiController.usage(usage[0]));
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

    private static Map<String, Object> chunk(String id, long created, String model, String text, String finish, Map<String, Object> usage) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("object", "text_completion");
        m.put("created", created);
        m.put("model", model);
        Map<String, Object> ch = new LinkedHashMap<>();
        ch.put("text", text == null ? "" : text);
        ch.put("index", 0);
        ch.put("logprobs", null);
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
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
