package com.llmate.controller;

import com.llmate.config.LlmateProperties;
import com.llmate.dto.*;
import com.llmate.exception.LlmAuthException;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmNoProviderFoundException;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.gateway.LlmGateway;
import com.llmate.model.*;
import com.llmate.provider.ProviderRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * LLMate REST API — every LLM operation in one controller.
 *
 * ┌─────────────────────────────────────────────────────────────────────┐
 * │ POST /api/v1/chat Blocking chat completion │
 * │ POST /api/v1/chat/stream SSE streaming (text/event-stream) │
 * │ POST /api/v1/chat/stream/json SSE streaming with JSON chunks │
 * │ POST /api/v1/embed Text → vector embeddings │
 * │ GET /api/v1/providers List active providers │
 * │ GET /api/v1/models Routing table (aliases + default) │
 * │ GET /api/v1/health Quick health summary │
 * ├─────────────────────────────────────────────────────────────────────┤
 * │ Standard Spring Boot Actuator endpoints: │
 * │ GET /actuator/health Full health (incl. providers) │
 * │ GET /actuator/prometheus Prometheus metrics │
 * │ GET /actuator/metrics Spring metrics explorer │
 * └─────────────────────────────────────────────────────────────────────┘
 */
@RestController
@RequestMapping("/api/v1")
public class LlmController {

    private static final Logger log = LoggerFactory.getLogger(LlmController.class);

    private final LlmGateway gateway;
    private final ProviderRegistry registry;
    private final LlmateProperties props;
    private final java.util.Optional<com.llmate.rag.LlmRagService> ragService;
    private final com.llmate.routing.LlmRouter router;

    public LlmController(LlmGateway gateway,
            ProviderRegistry registry,
            LlmateProperties props,
            java.util.Optional<com.llmate.rag.LlmRagService> ragService,
            com.llmate.routing.LlmRouter router) {
        this.router = router;
        this.gateway = gateway;
        this.registry = registry;
        this.props = props;
        this.ragService = ragService;
    }

    // ══════════════════════════════════════════════════════════
    // POST /api/v1/chat — Blocking chat completion
    // ══════════════════════════════════════════════════════════
    /**
     * Synchronous (blocking) chat completion.
     *
     * <pre>
     * curl -X POST http://localhost:8080/api/v1/chat \
     *   -H "Content-Type: application/json" \
     *   -d '{
     *     "model": "fast",
     *     "messages": [
     *       {"role":"system","content":"You are a helpful Java tutor."},
     *       {"role":"user",  "content":"What is a record in Java 21?"}
     *     ]
     *   }'
     * </pre>
     */
    /** {@code x-llmate-deployment-id} and {@code x-llmate-api-base} (host only) of the serving deployment, if any. */
    private ResponseEntity.BodyBuilder deploymentHeaders(ResponseEntity.BodyBuilder b, String servedBy) {
        gateway.router().deployments().deploymentOfServedBy(servedBy).ifPresent(d -> {
            b.header("x-llmate-deployment-id", d.id());
            String host = com.llmate.routing.DeploymentRegistry.apiBaseHost(d.baseUrl());
            if (host != null) {
                b.header("x-llmate-api-base", host);
            }
            long[] left = gateway.router().deployments().remaining(d);
            if (left[0] >= 0) {
                b.header("x-ratelimit-limit-requests", String.valueOf(d.rpm()))
                        .header("x-ratelimit-remaining-requests", String.valueOf(left[0]));
            }
            if (left[1] >= 0) {
                b.header("x-ratelimit-limit-tokens", String.valueOf(d.tpm()))
                        .header("x-ratelimit-remaining-tokens", String.valueOf(left[1]));
            }
            // LiteLLM spellings of the input / output token and day windows (remaining only, no limit header)
            if (left[2] >= 0) {
                b.header("x-ratelimit-remaining-input-tokens", String.valueOf(left[2]));
            }
            if (left[3] >= 0) {
                b.header("x-ratelimit-remaining-output-tokens", String.valueOf(left[3]));
            }
            if (left[4] >= 0) {
                b.header("x-ratelimit-remaining-requests-day", String.valueOf(left[4]));
            }
            if (left[5] >= 0) {
                b.header("x-ratelimit-remaining-tokens-day", String.valueOf(left[5]));
            }
        });
        return b;
    }

    /** {@code x-llmate-response-cost}, {@code -input} and {@code -output} (LiteLLM cost headers); 0 for a cache hit. */
    private ResponseEntity.BodyBuilder costHeaders(ResponseEntity.BodyBuilder b, String servedBy,
            com.llmate.model.LlmUsage usage) {
        double in = 0;
        double out = 0;
        double cacheRead = 0;
        double cacheWrite = 0;
        if (!"cache".equals(servedBy)) {
            var c = gateway.costOfServed(servedBy, usage);
            if (c == null) {
                return b;
            }
            in = c.input();
            out = c.output();
            cacheRead = c.cacheRead();
            cacheWrite = c.cacheWrite();
        }
        b.header("x-llmate-response-cost", fmtCost(in + out + cacheRead + cacheWrite))
                .header("x-llmate-response-cost-input", fmtCost(in))
                .header("x-llmate-response-cost-output", fmtCost(out));
        if (cacheRead > 0 || cacheWrite > 0) {
            b.header("x-llmate-response-cost-cache-read", fmtCost(cacheRead))
                    .header("x-llmate-response-cost-cache-write", fmtCost(cacheWrite));
        }
        return b;
    }

    private static String fmtCost(double v) {
        return String.format(java.util.Locale.ROOT, "%.8f", v);
    }

    private ResponseEntity.BodyBuilder routed(ResponseEntity.BodyBuilder b,
            com.llmate.gateway.NonChatCallLoop.OpResult<?> r) {
        deploymentHeaders(b, r.servedBy());
        if ("cache".equals(r.servedBy())) {
            b.header("x-llmate-cache-hit", "true");
        }
        if (r.cacheKey() != null) {
            b.header("x-llmate-cache-key", r.cacheKey());
        }
        if (r.servedBy() != null) {
            b.header("x-llmate-served-by", r.servedBy());
        }
        if (r.attempted() != null && !r.attempted().isEmpty()) {
            b.header("x-llmate-attempted", String.join(",", r.attempted()));
        }
        if (r.group() != null) {
            b.header("x-llmate-model-group", r.group());
            b.header("x-llmate-duration-ms", String.valueOf(r.durationMs()));
        }
        return b.header("x-llmate-fallback-depth", String.valueOf(r.fallbackDepth()))
                .header("x-llmate-retries", String.valueOf(r.retries()));
    }

    @PostMapping("/chat")
    public ResponseEntity<ChatResponseDto> chat(@RequestBody ChatRequestDto body,
            @org.springframework.web.bind.annotation.RequestHeader(value = "Cache-Control", required = false) String cacheControl,
            @org.springframework.web.bind.annotation.RequestHeader Map<String, String> headers) {
        applyCacheControlHeader(body, cacheControl);
        applyClientHeaders(body, headers);
        log.debug("POST /api/v1/chat  model={} messages={}", body.getModel(),
                body.getMessages() != null ? body.getMessages().size() : 0);
        LlmChatResponse response = gateway.chat(toRequest(body));
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        deploymentHeaders(ok, response.getServedBy());
        if (response.getServedBy() != null) {
            ok.header("x-llmate-served-by", response.getServedBy());
        }
        if (response.getAttempted() != null && !response.getAttempted().isEmpty()) {
            ok.header("x-llmate-attempted", String.join(",", response.getAttempted()));
        }
        ok.header("x-llmate-fallback-depth", String.valueOf(response.getFallbackDepth()));
        ok.header("x-llmate-retries", String.valueOf(response.getRetries()));
        if (response.getModelGroup() != null) {
            ok.header("x-llmate-model-group", response.getModelGroup());
        }
        if (response.getDurationMs() != null) {
            ok.header("x-llmate-duration-ms", String.valueOf(response.getDurationMs()));
        }
        if (response.isCacheHit() && response.getSemanticSimilarity() == null) {
            ok.header("x-llmate-cache-hit", "true");
        }
        if (response.getSemanticSimilarity() != null) {
            ok.header("x-llmate-cache-hit", "semantic");
            ok.header("x-llmate-semantic-similarity", String.valueOf(response.getSemanticSimilarity()));
        }
        if (response.getCacheKey() != null) {
            ok.header("x-llmate-cache-key", response.getCacheKey());
        }
        if (response.getCost() != null) {
            if (response.isCacheHit()) {
                costHeaders(ok, "cache", null);
            } else {
                costHeaders(ok, response.getServedBy(), response.getUsage());
            }
        }
        ChatResponseDto dto = ChatResponseDto.from(response);
        if (props.getRouting().isExposeDecision() || includeRouting(body)) {
            dto.setRouting(ChatResponseDto.routingOf(response));
        }
        return ok.body(dto);
    }

    private static boolean includeRouting(ChatRequestDto body) {
        if (body.getIncludeRouting() != null) {
            return body.getIncludeRouting();
        }
        Object v = body.getProviderOptions() == null ? null : body.getProviderOptions().get("include_routing");
        return Boolean.TRUE.equals(v) || (v instanceof String s && Boolean.parseBoolean(s.trim()));
    }

    // ══════════════════════════════════════════════════════════
    // POST /api/v1/route/dry-run — what would the router do?
    // ══════════════════════════════════════════════════════════
    /**
     * Resolves a chat request without calling any provider: returns the chosen provider/model, the
     * fallback-chain lookup keys and the chains per failure kind.
     */
    @PostMapping("/route/dry-run")
    public ResponseEntity<Map<String, Object>> routeDryRun(@RequestBody ChatRequestDto body) {
        LlmChatRequest req = LlmChatRequest.builder()
                .provider(body.getProvider())
                .model(body.getModel())
                .userMessage("dry-run")
                .providerOptions(body.getProviderOptions() == null ? Map.of() : body.getProviderOptions())
                .build();
        return ResponseEntity.ok(router.explain(req));
    }

    /** Every model name reachable from {@code model} through the fallback chains, with the chain family of each hop. */
    @GetMapping("/route/reach")
    public Map<String, Object> routeReach(@RequestParam String model) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model", model);
        out.put("reachable", gateway.router().fallbackChains().reach(model));
        return out;
    }

    // ══════════════════════════════════════════════════════════
    // POST /api/v1/chat/stream — SSE plain-text streaming
    // ══════════════════════════════════════════════════════════
    /**
     * Server-Sent Events streaming — each event is a raw text token delta.
     *
     * <pre>
     * curl -N -X POST http://localhost:8080/api/v1/chat/stream \
     *   -H "Content-Type: application/json" \
     *   -H "Accept: text/event-stream" \
     *   -d '{"model":"smart","messages":[{"role":"user","content":"Count from 1 to 5 slowly"}]}'
     *
     * # Output:
     * data: 1
     * data: ,
     * data:  2
     * data: ,
     * data:  3
     * ...
     * </pre>
     */
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public reactor.core.publisher.Mono<ResponseEntity<Flux<String>>> chatStream(@RequestBody ChatRequestDto body,
            @org.springframework.web.bind.annotation.RequestHeader Map<String, String> headers) {
        applyClientHeaders(body, headers);
        log.debug("POST /api/v1/chat/stream  model={}", body.getModel());
        // a queued stream waits without holding the request thread; the header needs the primary, known after admission
        return gateway.chatStreamPlanAsync(toRequest(body)).map(plan -> ResponseEntity.ok()
                .header("x-llmate-primary", plan.primary())
                .body(plan.flux()
                        .filter(chunk -> !chunk.isFinished() && !chunk.getDeltaContent().isEmpty())
                        .map(LlmStreamChunk::getDeltaContent)));
    }

    // ══════════════════════════════════════════════════════════
    // POST /api/v1/chat/stream/json — SSE JSON chunk streaming
    // ══════════════════════════════════════════════════════════
    /**
     * Streaming with structured JSON per chunk — useful for JavaScript EventSource
     * or clients
     * that need metadata (provider, model, done flag) alongside each token.
     *
     * <pre>
     * curl -N -X POST http://localhost:8080/api/v1/chat/stream/json \
     *   -H "Content-Type: application/json" \
     *   -H "Accept: text/event-stream" \
     *   -d '{"model":"fast","messages":[{"role":"user","content":"Hello LLMate!"}]}'
     *
     * # Each SSE event:
     * data: {"id":"abc","provider":"openai","model":"gpt-4o-mini","delta":"Hello","done":false}
     * data: {"id":"abc","provider":"openai","model":"gpt-4o-mini","delta":"!","done":false}
     * data: {"id":"abc","provider":"openai","model":"gpt-4o-mini","delta":"","done":true}
     * </pre>
     */
    @PostMapping(value = "/chat/stream/json", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public reactor.core.publisher.Mono<ResponseEntity<Flux<org.springframework.http.codec.ServerSentEvent<Map<String, Object>>>>> chatStreamJson(
            @RequestBody ChatRequestDto body,
            @org.springframework.web.bind.annotation.RequestHeader Map<String, String> headers) {
        applyClientHeaders(body, headers);
        log.debug("POST /api/v1/chat/stream/json  model={}", body.getModel());
        return gateway.chatStreamPlanAsync(toRequest(body)).map(plan -> ResponseEntity.ok().header("x-llmate-primary", plan.primary()).body(plan.flux()
                .map(chunk -> {
                    Map<String, Object> event = new LinkedHashMap<>();
                    event.put("id", chunk.getId());
                    event.put("provider", chunk.getProvider());
                    event.put("model", chunk.getModel());
                    event.put("delta", chunk.getDeltaContent());
                    event.put("done", chunk.isFinished());
                    if (chunk.getToolCalls() != null && !chunk.getToolCalls().isEmpty()) {
                        event.put("tool_calls", ChatMessageDto.from(new LlmMessage(MessageRole.ASSISTANT, "", chunk.getToolCalls(), null, null)).getToolCalls());
                    }
                    if (chunk.getProviderOptions() != null) {
                        event.put("providerOptions", chunk.getProviderOptions());
                    }
                    boolean routing = chunk.getProviderOptions() != null
                            && chunk.getProviderOptions().containsKey("routing");
                    var sse = org.springframework.http.codec.ServerSentEvent.<Map<String, Object>>builder(event);
                    return (routing ? sse.event("llmate-routing") : sse).build();
                })));
    }

    // ══════════════════════════════════════════════════════════
    // POST /api/v1/embed — Text embeddings
    // ══════════════════════════════════════════════════════════
    /**
     * Generate vector embeddings for one or more input strings.
     *
     * <pre>
     * curl -X POST http://localhost:8080/api/v1/embed \
     *   -H "Content-Type: application/json" \
     *   -d '{
     *     "provider": "openai",
     *     "model":    "text-embedding-3-small",
     *     "inputs":   ["Semantic search is powerful", "LLMate routes LLM calls"]
     *   }'
     *
     * # Ollama embeddings (free, local):
     * # { "provider":"ollama", "model":"nomic-embed-text", "inputs":["Hello world"] }
     * </pre>
     */
    @PostMapping("/embed")
    public ResponseEntity<EmbeddingResponseDto> embed(@RequestBody EmbeddingRequestDto body) {
        log.debug("POST /api/v1/embed  provider={} model={} inputs={}",
                body.getProvider(), body.getModel(), body.getInputs() != null ? body.getInputs().size() : 0);
        LlmEmbeddingRequest request = new LlmEmbeddingRequest(
                body.getProvider(),
                body.getModel(),
                body.getInputs() != null ? body.getInputs() : List.of(),
                body.getTenantId(), body.getSessionId());
        var res = gateway.embedWithMeta(request, body.getNumRetries(), body.getTimeout(), gateway.router().effectiveTags(body.getTags()));
        var embedCost = gateway.costOfServed(res.servedBy(), res.value().getUsage());
        if (embedCost != null) {
            gateway.recordSpendOfServed(res.servedBy(), embedCost.total());
        }
        return costHeaders(routed(ResponseEntity.ok(), res), res.servedBy(), res.value().getUsage())
                .body(EmbeddingResponseDto.from(res.value()));
    }

    // ══════════════════════════════════════════════════════════
    // GET /api/v1/providers — List registered providers
    // ══════════════════════════════════════════════════════════
    /**
     * Returns all registered providers with their capabilities and availability.
     *
     * <pre>
     * curl http://localhost:8080/api/v1/providers
     *
     * # Response:
     * [
     *   { "providerId":"openai",    "displayName":"OpenAI",        "available":true,  "capabilities":["CHAT","STREAMING","EMBEDDINGS","TOOL_CALLING","VISION","JSON_MODE"] },
     *   { "providerId":"anthropic", "displayName":"Anthropic",     "available":true,  "capabilities":["CHAT","STREAMING","TOOL_CALLING","VISION"] },
     *   { "providerId":"ollama",    "displayName":"Ollama (local)","available":false, "capabilities":["CHAT","STREAMING","EMBEDDINGS"] }
     * ]
     * </pre>
     */
    @GetMapping("/providers")
    public List<ProviderInfoDto> providers() {
        return registry.all().stream()
                .map(a -> ProviderInfoDto.from(a, gateway.cooldowns().activeFor(a.providerId()), gateway.cooldowns().isAvailable(a))
                        .withBudget(budgetView("provider:" + a.providerId().toLowerCase(java.util.Locale.ROOT))))
                .sorted((a, b) -> a.getProviderId().compareTo(b.getProviderId()))
                .toList();
    }

    /** {@code {limit, period, spent, remaining}} of the budget named {@code name} ({@code provider:<id>}), or null without one. */
    private Map<String, Object> budgetView(String name) {
        var budgets = gateway.router().deployments().budgets();
        var limit = budgets.all().get(name);
        if (limit == null) {
            return null;
        }
        double spent = budgets.spent(name);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("limit", limit.limit());
        m.put("period", limit.period().toString());
        m.put("spent", spent);
        m.put("remaining", Math.max(0, limit.limit() - spent));
        return m;
    }

    // ══════════════════════════════════════════════════════════
    // GET /api/v1/models — Routing table
    // ══════════════════════════════════════════════════════════
    /**
     * The declared routing groups by name, with their members and priority settings, so {@code /models} marks which
     * groups are unions of other groups (their deployments are also listed under {@code groups}).
     */
    static Map<String, Object> routingGroupsView(List<LlmateProperties.RoutingConfig.RoutingGroup> defs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (var rg : defs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("members", rg.getMembers());
            m.put("priorityMode", rg.isPriorityMode());
            if (!rg.getMemberPriorities().isEmpty()) {
                m.put("memberPriorities", new LinkedHashMap<>(rg.getMemberPriorities()));
            }
            out.put(rg.getName(), m);
        }
        return out;
    }

    /**
     * Returns the current routing table: aliases, default provider/model,
     * fallbacks.
     * Useful for debugging routing issues without reading application.properties.
     *
     * <pre>
     * curl http://localhost:8080/api/v1/models
     * </pre>
     */
    @GetMapping("/models")
    public Map<String, Object> models() {
        var routing = props.getRouting();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("defaultProvider", routing.getDefaultProvider());
        result.put("defaultModel", routing.getDefaultModel());
        result.put("aliases", routing.visibleAliases());
        result.put("fallbacks", routing.getFallbacks());
        Map<String, Object> groups = new LinkedHashMap<>();
        var stats = gateway.router().deployments();
        for (String g : stats.groups()) {
            groups.put(g, stats.deployments(g).stream().map(d -> {
                String key = d.id() + "/" + d.model();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", d.id());
                m.put("type", d.providerType());
                m.put("model", d.model());
                m.put("weight", d.weight());
                m.put("order", d.order());
                Integer window = stats.maxInputTokensOf(d);
                if (window != null) {
                    m.put("maxInputTokens", window);
                    m.put("maxInputTokensFrom", stats.hasOwnMaxInputTokens(d.id()) ? "deployment" : "catalogue");
                }
                var budget = stats.budgets().all().get("deployment:" + d.id());
                if (budget != null) {
                    double spent = stats.budgets().spent("deployment:" + d.id());
                    m.put("budget", Map.of("limit", budget.limit(), "period", budget.period().toString(),
                            "spent", spent, "remaining", Math.max(0, budget.limit() - spent)));
                }
                if (stats.maxOutputTokensOf(d) != null) {
                    m.put("maxOutputTokens", stats.maxOutputTokensOf(d));
                }
                stats.info(d).ifPresent(i -> {
                    if (i.blendedCost() != null && stats.costOf(d.id()) == null) {
                        m.put("catalogCostPerMillionTokens", i.blendedCost());
                    }
                });
                if (stats.costOf(d.id()) != null) {
                    m.put("costPerMillionTokens", stats.costOf(d.id()));
                }
                String priceFrom = stats.priceSource(d);
                if (priceFrom != null) {
                    stats.byId(d.id()).flatMap(stats::price).ifPresent(pr -> {
                        m.put("inputCostPerMillion", pr[0]);
                        m.put("outputCostPerMillion", pr[1]);
                        if (pr.length > 2 && !Double.isNaN(pr[2])) {
                            m.put("cacheReadCostPerMillion", pr[2]);
                        }
                        if (pr.length > 3 && !Double.isNaN(pr[3])) {
                            m.put("cacheWriteCostPerMillion", pr[3]);
                        }
                    });
                    m.put("priceFrom", priceFrom);
                }
                if (!d.tags().isEmpty()) {
                    m.put("tags", new java.util.TreeSet<>(d.tags()));
                }
                m.put("maxParallelRequests", d.maxParallelRequests());
                m.put("rpm", d.rpm());
                m.put("tpm", d.tpm());
                if (d.cooldownTime() != null) {
                    m.put("cooldownTime", d.cooldownTime().toString());
                }
                m.put("inFlight", stats.stats().inFlight(key));
                m.put("avgLatencyMs", stats.stats().latency(key));
                m.put("coolingDown", gateway.cooldowns().isCoolingDown(key));
                return m;
            }).toList());
        }
        result.put("strategy", stats.strategy().name());
        Map<String, String> overrides = new LinkedHashMap<>();
        for (String g : stats.groups()) {
            if (stats.strategyOf(g) != stats.strategy()) {
                overrides.put(g, stats.strategyOf(g).name());
            }
        }
        result.put("groupStrategies", overrides);
        Map<String, Object> pricing = new LinkedHashMap<>();
        for (String g : stats.groups()) {
            var ds = stats.deployments(g);
            var range = com.llmate.routing.CostCalculator.groupPricing(
                    ds.stream().map(d -> stats.byId(d.id()).flatMap(stats::price).orElse(null)).toList(), ds.size());
            if (range != null) {
                pricing.put(g, range);
            }
        }
        result.put("groupPricing", pricing);
        result.put("groups", groups);
        result.put("routingGroups", routingGroupsView(routing.getRoutingGroups()));
        result.put("implicitDeployments", stats.implicitDeployments().stream().map(d -> Map.of(
                "id", d.id(), "group", d.group(), "model", d.model(),
                "coolingDown", gateway.cooldowns().isCoolingDown(d.id()))).toList());
        return result;
    }

    // ══════════════════════════════════════════════════════════
    // GET /api/v1/health — Quick gateway health summary
    // ══════════════════════════════════════════════════════════
    /**
     * Lightweight health check — returns provider availability at a glance.
     *
     * <pre>
     * curl http://localhost:8080/api/v1/health
     *
     * # Response:
     * {
     *   "status": "UP",
     *   "availableProviders": 2,
     *   "totalProviders": 3,
     *   "providers": [
     *     {"id":"openai",    "available":true},
     *     {"id":"anthropic", "available":true},
     *     {"id":"ollama",    "available":false}
     *   ]
     * }
     * </pre>
     *
     * For full Spring Boot health (including disk, DB, etc.) use /actuator/health
     * instead.
     */
    /** Latest background probe of each deployment / provider (LiteLLM {@code /health}); a result older than the staleness window is flagged. */
    @GetMapping("/health/deployments")
    public ResponseEntity<Map<String, Object>> deploymentHealth() {
        var hc = gateway.healthChecker();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", hc != null);
        if (hc == null) {
            return ResponseEntity.ok(body);
        }
        long now = System.currentTimeMillis();
        body.put("intervalMs", hc.interval().toMillis());
        body.put("staleAfterMs", hc.staleAfter().toMillis());
        List<Map<String, Object>> list = new java.util.ArrayList<>();
        for (var r : hc.results()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id());
            m.put("healthy", r.healthy());
            m.put("checkedAt", java.time.Instant.ofEpochMilli(r.checkedAtMillis()).toString());
            m.put("ageMs", now - r.checkedAtMillis());
            m.put("stale", now - r.checkedAtMillis() > hc.staleAfter().toMillis());
            if (r.error() != null) {
                m.put("error", r.error());
            }
            list.add(m);
        }
        body.put("results", list);
        return ResponseEntity.ok(body);
    }

    private volatile com.llmate.store.SharedStore sharedStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSharedStore(com.llmate.store.SharedStore store) {
        this.sharedStore = store;
    }

    /** Shared store state for the health summary: backend type, breaker state and a liveness ping. */
    Map<String, Object> storeHealth() {
        Map<String, Object> m = new LinkedHashMap<>();
        String type = props.getStore().getType() == null ? "memory" : props.getStore().getType();
        m.put("type", type);
        com.llmate.store.SharedStore st = sharedStore;
        if (st != null && !"memory".equalsIgnoreCase(type)) {
            if (st instanceof com.llmate.store.GuardedStore g) {
                m.put("breaker", g.state());
            }
            m.put("alive", st.ping());
        }
        return m;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        long available = registry.all().stream().filter(gateway.cooldowns()::isAvailable).count();
        long total = registry.size();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", available > 0 ? "UP" : "DOWN");
        body.put("application", "LLMate");
        body.put("availableProviders", available);
        body.put("totalProviders", total);
        body.put("store", storeHealth());
        if (props.getRouting().getQueue().isEnabled()) {
            var aq = router.admission();
            body.put("queue", Map.of("queued", aq.totalQueued(), "timedOut", aq.totalTimedOut(), "waitedMs", aq.totalWaitedMs()));
        }
        body.put("providers", registry.all().stream()
                .map(a -> Map.of(
                        "id", a.providerId(),
                        "name", a.displayName(),
                        "available", gateway.cooldowns().isAvailable(a),
                        "capabilities", a.capabilities().stream().map(Enum::name).sorted().toList()))
                .toList());

        int status = available > 0 ? 200 : 503;
        return ResponseEntity.status(status).body(body);
    }

    // ==============================================================
    // POST /api/v1/images/generate — Image generation
    // ==============================================================

    @PostMapping("/images/generate")
    public ResponseEntity<?> generateImage(@RequestBody ImageRequestDto body) {
        log.info(">> POST /api/v1/images/generate provider={} prompt={}",
                body.getProvider(),
                body.getPrompt() != null ? body.getPrompt().substring(0, Math.min(50, body.getPrompt().length()))
                        : "null");

        if (body.getPrompt() == null || body.getPrompt().isBlank()) {
            return ResponseEntity.badRequest().body(ErrorDto.of("InvalidRequest", "prompt is required"));
        }

        LlmImageRequest request = new LlmImageRequest(
                body.getProvider(), body.getPrompt(), body.getModel(),
                body.getN() != null ? body.getN() : 1,
                body.getSize() != null ? body.getSize() : "1024x1024",
                body.getQuality() != null ? body.getQuality() : "standard",
                body.getStyle() != null ? body.getStyle() : "vivid",
                body.getOptions() != null ? body.getOptions() : Map.of());

        var meta = gateway.generateImageWithMeta(request, body.getNumRetries(), body.getTimeout(), gateway.router().effectiveTags(body.getTags()));
        LlmImageResponse response = meta.value();

        List<ImageResponseDto.ImageData> data = response.getImages().stream()
                .map(img -> new ImageResponseDto.ImageData(img.getUrl(), img.getB64Json(), img.getRevisedPrompt()))
                .toList();

        Double imgCost = gateway.imageCostOfServed(meta.servedBy(), data.size(), request.getSize(), request.getQuality());
        var imgOk = routed(ResponseEntity.ok(), meta);
        gateway.recordSpendOfServed(meta.servedBy(), imgCost);
        if (imgCost != null) {
            imgOk.header("x-llmate-response-cost", fmtCost(imgCost));
        }
        return imgOk.body(new ImageResponseDto(
                response.getProvider(), response.getModel(), data,
                response.getCreatedAt() != null ? response.getCreatedAt().toEpochMilli()
                        : System.currentTimeMillis()));
    }

    // ==============================================================
    // POST /api/v1/audio/tts — Text-to-speech
    // ==============================================================

    @PostMapping("/audio/tts")
    public ResponseEntity<?> textToSpeech(@RequestBody TtsRequestDto body) {
        log.info(">> POST /api/v1/audio/tts provider={} voice={}",
                body.getProvider(), body.getVoice());

        if (body.getInput() == null || body.getInput().isBlank()) {
            return ResponseEntity.badRequest().body(ErrorDto.of("InvalidRequest", "input text is required"));
        }

        LlmTtsRequest request = new LlmTtsRequest(
                body.getProvider(),
                body.getModel() != null ? body.getModel() : "tts-1",
                body.getInput(),
                body.getVoice() != null ? body.getVoice() : "alloy",
                body.getSpeed() != null ? body.getSpeed() : 1.0f,
                body.getResponseFormat() != null ? body.getResponseFormat() : "mp3");

        var meta = gateway.textToSpeechWithMeta(request, body.getNumRetries(), body.getTimeout(), gateway.router().effectiveTags(body.getTags()));
        LlmTtsResponse response = meta.value();

        String mediaType = switch (response.getFormat()) {
            case "wav" -> "audio/wav";
            case "opus" -> "audio/opus";
            case "aac" -> "audio/aac";
            case "flac" -> "audio/flac";
            default -> "audio/mpeg";
        };

        var ttsOk = routed(ResponseEntity.ok(), meta);
        Double ttsCost = gateway.characterCostOfServed(meta.servedBy(), body.getInput().length());
        gateway.recordSpendOfServed(meta.servedBy(), ttsCost);
        if (ttsCost != null) {
            ttsOk.header("x-llmate-response-cost", fmtCost(ttsCost));
        }
        return ttsOk
                .contentType(MediaType.parseMediaType(mediaType))
                .body(response.getAudio());
    }

    // ==============================================================
    // POST /api/v1/audio/transcriptions — Speech-to-text (OpenAI multipart shape)
    // ==============================================================

    @PostMapping(value = "/audio/transcriptions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> transcribe(
            @org.springframework.web.bind.annotation.RequestPart("file") org.springframework.web.multipart.MultipartFile file,
            @org.springframework.web.bind.annotation.RequestParam(value = "model", required = false) String model,
            @org.springframework.web.bind.annotation.RequestParam(value = "provider", required = false) String provider,
            @org.springframework.web.bind.annotation.RequestParam(value = "language", required = false) String language,
            @org.springframework.web.bind.annotation.RequestParam(value = "prompt", required = false) String prompt,
            @org.springframework.web.bind.annotation.RequestParam(value = "response_format", required = false) String responseFormat,
            @org.springframework.web.bind.annotation.RequestParam(value = "temperature", required = false) Float temperature,
            @org.springframework.web.bind.annotation.RequestParam(value = "tags", required = false) List<String> tags,
            @org.springframework.web.bind.annotation.RequestParam(value = "num_retries", required = false) Integer numRetries,
            @org.springframework.web.bind.annotation.RequestParam(value = "timeout", required = false) Double timeout)
            throws java.io.IOException {
        log.info(">> POST /api/v1/audio/transcriptions provider={} model={} bytes={}", provider, model,
                file == null ? 0 : file.getSize());
        if (file == null || file.isEmpty()) {
            return ResponseEntity.badRequest().body(ErrorDto.of("InvalidRequest", "file is required"));
        }
        String name = file.getOriginalFilename() == null || file.getOriginalFilename().isBlank() ? "audio"
                : file.getOriginalFilename();
        var audio = new org.springframework.core.io.ByteArrayResource(file.getBytes()) {
            @Override
            public String getFilename() {
                return name; // the upstream API reads the format from the file name
            }
        };
        LlmTranscriptionRequest request = new LlmTranscriptionRequest(provider, model != null ? model : "whisper-1",
                audio, language, prompt, responseFormat != null ? responseFormat : "json", temperature);
        var meta = gateway.transcribeWithMeta(request, numRetries, timeout, gateway.router().effectiveTags(tags));
        LlmTranscriptionResponse response = meta.value();
        var ok = routed(ResponseEntity.ok(), meta);
        Double cost = gateway.transcriptionCostOfServed(meta.servedBy(), response);
        gateway.recordSpendOfServed(meta.servedBy(), cost);
        if (cost != null) {
            ok.header("x-llmate-response-cost", fmtCost(cost));
        }
        String fmt = responseFormat == null ? "json" : responseFormat;
        if (fmt.equals("text")) {
            return ok.contentType(MediaType.TEXT_PLAIN).body(response.getText());
        }
        if (fmt.equals("srt") || fmt.equals("vtt")) {
            if (response.getSegments() == null || response.getSegments().isEmpty()) {
                return ResponseEntity.badRequest().body(ErrorDto.of("InvalidRequest",
                        "response_format " + fmt + " needs segment timestamps, which this provider did not return"));
            }
            return ok.contentType(MediaType.TEXT_PLAIN).body(subtitles(response.getSegments(), fmt.equals("vtt")));
        }
        var body = new java.util.LinkedHashMap<String, Object>();
        body.put("text", response.getText());
        if (response.getLanguage() != null) {
            body.put("language", response.getLanguage());
        }
        if (response.getDuration() != null) {
            body.put("duration", response.getDuration());
        }
        if (response.getSegments() != null) {
            body.put("segments", response.getSegments());
        }
        body.put("provider", response.getProvider());
        body.put("model", response.getModel());
        return ok.contentType(MediaType.APPLICATION_JSON).body(body);
    }

    /** SubRip ({@code 00:00:01,500}) or WebVTT ({@code 00:00:01.500}, header line) text of timed segments. */
    public static String subtitles(List<LlmTranscriptionResponse.Segment> segments, boolean vtt) {
        StringBuilder sb = new StringBuilder(vtt ? "WEBVTT\n\n" : "");
        int i = 1;
        for (var sg : segments) {
            if (!vtt) {
                sb.append(i++).append('\n');
            }
            sb.append(stamp(sg.getStart(), vtt)).append(" --> ").append(stamp(sg.getEnd(), vtt)).append('\n')
                    .append(sg.getText() == null ? "" : sg.getText().strip()).append("\n\n");
        }
        return sb.toString();
    }

    private static String stamp(double sec, boolean vtt) {
        long ms = Math.round(sec * 1000);
        return String.format("%02d:%02d:%02d%c%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, vtt ? '.' : ',', ms % 1000);
    }

    // ==============================================================
    // POST /api/v1/moderation — Content moderation
    // ==============================================================

    @PostMapping("/moderation")
    public ResponseEntity<?> moderate(@RequestBody ModerationRequestDto body) {
        log.info(">> POST /api/v1/moderation provider={}", body.getProvider());

        if (body.getInput() == null || body.getInput().isBlank()) {
            return ResponseEntity.badRequest().body(ErrorDto.of("InvalidRequest", "input text is required"));
        }

        LlmModerationRequest request = new LlmModerationRequest(
                body.getProvider(), body.getModel(), body.getInput());

        var meta = gateway.moderateWithMeta(request, body.getNumRetries(), body.getTimeout(), gateway.router().effectiveTags(body.getTags()));
        LlmModerationResponse response = meta.value();

        return routed(ResponseEntity.ok(), meta).body(new ModerationResponseDto(
                response.getProvider(), response.getModel(), response.isFlagged(),
                response.getCategories(), response.getScores()));
    }

    // ==============================================================
    // POST /api/v1/rag/ingest — Document ingestion for RAG
    // ==============================================================

    @PostMapping("/rag/ingest")
    public ResponseEntity<?> ragIngest(@RequestBody Map<String, String> body) {
        log.info(">> POST /api/v1/rag/ingest");

        String documentId = body.getOrDefault("documentId", java.util.UUID.randomUUID().toString());
        String title = body.getOrDefault("title", "Untitled");
        String content = body.get("content");

        if (content == null || content.isBlank()) {
            return ResponseEntity.badRequest().body(ErrorDto.of("InvalidRequest", "content is required"));
        }

        if (ragService.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("message", "RAG service not enabled. Set llmate.rag.enabled=true in application.properties.");
            return ResponseEntity.status(503).body(result);
        }

        int chunks = ragService.get().ingest(documentId, title, content);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("documentId", documentId);
        result.put("title", title);
        result.put("chunks", chunks);
        result.put("message", "Document ingested successfully");
        return ResponseEntity.ok(result);
    }

    // ==============================================================
    // POST /api/v1/rag/query — RAG-augmented query
    // ==============================================================

    @PostMapping("/rag/query")
    public ResponseEntity<?> ragQuery(@RequestBody Map<String, String> body) {
        log.info(">> POST /api/v1/rag/query");

        String query = body.get("query");
        if (query == null || query.isBlank()) {
            return ResponseEntity.badRequest().body(ErrorDto.of("InvalidRequest", "query is required"));
        }

        if (ragService.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("message", "RAG service not enabled. Set llmate.rag.enabled=true in application.properties.");
            return ResponseEntity.status(503).body(result);
        }

        String augmentedPrompt = ragService.get().buildAugmentedPrompt(query);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("augmentedPrompt", augmentedPrompt);
        result.put("documentsSearched", ragService.get().listDocuments().size());
        result.put("chunksSearched", ragService.get().chunkCount());
        return ResponseEntity.ok(result);
    }

    // ==============================================================
    // GET /api/v1/memory/stats — Chat memory statistics
    // ==============================================================

    @GetMapping("/memory/stats")
    public ResponseEntity<?> memoryStats() {
        return ResponseEntity.ok(gateway.memory().stats());
    }

    // ==============================================================
    // DELETE /api/v1/memory/{sessionId} — Clear session memory
    // ==============================================================

    @DeleteMapping("/memory/{sessionId}")
    public ResponseEntity<?> memoryClear(@PathVariable String sessionId) {
        gateway.memory().clearSession(sessionId);
        Map<String, String> result = new LinkedHashMap<>();
        result.put("message", "Session '" + sessionId + "' cleared");
        return ResponseEntity.ok(result);
    }

    // ==============================================================
    // Exception Handlers
    // ==============================================================

    /**
     * Stores the client headers a model group may forward under {@code providerOptions.client_headers}; the gateway
     * picks the targets that get them ({@code routing.forward-client-headers}). Explicit providerOptions win.
     */
    public static void applyClientHeaders(ChatRequestDto body, Map<String, String> headers) {
        Map<String, String> forwardable = com.llmate.routing.ClientHeaders.forwardable(headers);
        if (forwardable.isEmpty() || (body.getProviderOptions() != null && body.getProviderOptions().containsKey(
                com.llmate.routing.ClientHeaders.OPTION))) {
            return;
        }
        Map<String, Object> opts = new LinkedHashMap<>();
        if (body.getProviderOptions() != null) {
            opts.putAll(body.getProviderOptions());
        }
        opts.put(com.llmate.routing.ClientHeaders.OPTION, forwardable);
        body.setProviderOptions(opts);
    }

    /** Folds the typed {@code cache} field and the {@code Cache-Control} header into {@code providerOptions.cache}; explicit providerOptions win. */
    static void applyCacheControlHeader(ChatRequestDto body, String header) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (header != null) {
            for (String part : header.split(",")) {
                String[] kv = part.trim().toLowerCase(java.util.Locale.ROOT).split("=", 2);
                switch (kv[0]) {
                    case "no-cache" -> merged.put("no-cache", true);
                    case "no-store" -> merged.put("no-store", true);
                    case "s-maxage", "max-age" -> {
                        if (kv.length == 2) {
                            merged.put("s-maxage", kv[1].trim());
                        }
                    }
                    default -> { }
                }
            }
        }
        if (body.getCache() != null) {
            merged.putAll(body.getCache());
        }
        if (body.getProviderOptions() != null && body.getProviderOptions().get("cache") instanceof Map<?, ?> m) {
            m.forEach((k, v) -> merged.put(String.valueOf(k), v));
        }
        if (merged.isEmpty()) {
            return;
        }
        Map<String, Object> opts = new LinkedHashMap<>();
        if (body.getProviderOptions() != null) {
            opts.putAll(body.getProviderOptions());
        }
        opts.put("cache", merged);
        body.setProviderOptions(opts);
    }

    /** Folds the typed {@code tags}, {@code sessionId} and {@code priority} fields into {@code providerOptions}; explicit providerOptions win. */
    static void applyTypedRoutingFields(ChatRequestDto body) {
        if (body.getTags() == null && body.getSessionId() == null && body.getPriority() == null) {
            return;
        }
        Map<String, Object> opts = new LinkedHashMap<>();
        if (body.getTags() != null) {
            opts.put("tags", body.getTags());
        }
        if (body.getSessionId() != null) {
            opts.put("session_id", body.getSessionId());
        }
        if (body.getPriority() != null) {
            opts.put("priority", body.getPriority());
        }
        if (body.getProviderOptions() != null) {
            opts.putAll(body.getProviderOptions());
        }
        body.setProviderOptions(opts);
    }

    private LlmChatRequest toRequest(ChatRequestDto body) {
        applyTypedRoutingFields(body);
        if (body.getIncludeRouting() != null) {
            Map<String, Object> opts = new LinkedHashMap<>();
            if (body.getProviderOptions() != null) {
                opts.putAll(body.getProviderOptions());
            }
            opts.put("include_routing", body.getIncludeRouting());
            body.setProviderOptions(opts);
        }
        List<LlmMessage> messages = body.getMessages() != null
                ? body.getMessages().stream().map(ChatMessageDto::toModel).toList()
                : List.of();

        if (messages.isEmpty()) {
            throw new IllegalArgumentException("Request must include at least one message");
        }

        return LlmChatRequest.builder()
                .provider(body.getProvider())
                .model(body.getModel())
                .messages(messages)
                .temperature(body.getTemperature() != null ? body.getTemperature() : 0.7)
                .maxTokens(body.getMaxTokens() != null ? body.getMaxTokens() : 4096)
                .tenantId(body.getTenantId())
                .topP(body.getTopP())
                .stop(body.getStop())
                .seed(body.getSeed())
                .user(body.getUser())
                .responseFormat(body.getResponseFormat())
                .responseSchema(body.getResponseSchema())
                .reasoningEffort(body.getReasoningEffort())
                .tools(body.getTools())
                .toolChoice(body.getToolChoice())
                .providerOptions(body.getProviderOptions() != null ? body.getProviderOptions() : Map.of())
                .build();
    }
}
