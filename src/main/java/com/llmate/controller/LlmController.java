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
 * │  POST  /api/v1/chat               Blocking chat completion          │
 * │  POST  /api/v1/chat/stream        SSE streaming (text/event-stream) │
 * │  POST  /api/v1/chat/stream/json   SSE streaming with JSON chunks    │
 * │  POST  /api/v1/embed              Text → vector embeddings          │
 * │  GET   /api/v1/providers          List active providers             │
 * │  GET   /api/v1/models             Routing table (aliases + default) │
 * │  GET   /api/v1/health             Quick health summary              │
 * ├─────────────────────────────────────────────────────────────────────┤
 * │  Standard Spring Boot Actuator endpoints:                           │
 * │  GET   /actuator/health           Full health (incl. providers)     │
 * │  GET   /actuator/prometheus       Prometheus metrics                │
 * │  GET   /actuator/metrics          Spring metrics explorer           │
 * └─────────────────────────────────────────────────────────────────────┘
 */
@RestController
@RequestMapping("/api/v1")
public class LlmController {

    private static final Logger log = LoggerFactory.getLogger(LlmController.class);

    private final LlmGateway          gateway;
    private final ProviderRegistry    registry;
    private final LlmateProperties    props;

    public LlmController(LlmGateway gateway,
                         ProviderRegistry registry,
                         LlmateProperties props) {
        this.gateway  = gateway;
        this.registry = registry;
        this.props    = props;
    }

    // ══════════════════════════════════════════════════════════
    // POST /api/v1/chat  —  Blocking chat completion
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
    @PostMapping("/chat")
    public ResponseEntity<ChatResponseDto> chat(@RequestBody ChatRequestDto body) {
        log.debug("POST /api/v1/chat  model={} messages={}", body.model(),
            body.messages() != null ? body.messages().size() : 0);
        LlmChatResponse response = gateway.chat(toRequest(body));
        return ResponseEntity.ok(ChatResponseDto.from(response));
    }

    // ══════════════════════════════════════════════════════════
    // POST /api/v1/chat/stream  —  SSE plain-text streaming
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
    public Flux<String> chatStream(@RequestBody ChatRequestDto body) {
        log.debug("POST /api/v1/chat/stream  model={}", body.model());
        return gateway.chatStream(toRequest(body))
            .filter(chunk -> !chunk.finished() && !chunk.deltaContent().isEmpty())
            .map(LlmStreamChunk::deltaContent);
    }

    // ══════════════════════════════════════════════════════════
    // POST /api/v1/chat/stream/json  —  SSE JSON chunk streaming
    // ══════════════════════════════════════════════════════════
    /**
     * Streaming with structured JSON per chunk — useful for JavaScript EventSource or clients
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
    public Flux<Map<String, Object>> chatStreamJson(@RequestBody ChatRequestDto body) {
        log.debug("POST /api/v1/chat/stream/json  model={}", body.model());
        return gateway.chatStream(toRequest(body))
            .map(chunk -> {
                Map<String, Object> event = new LinkedHashMap<>();
                event.put("id",       chunk.id());
                event.put("provider", chunk.provider());
                event.put("model",    chunk.model());
                event.put("delta",    chunk.deltaContent());
                event.put("done",     chunk.finished());
                return event;
            });
    }

    // ══════════════════════════════════════════════════════════
    // POST /api/v1/embed  —  Text embeddings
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
            body.provider(), body.model(), body.inputs() != null ? body.inputs().size() : 0);
        LlmEmbeddingRequest request = new LlmEmbeddingRequest(
            body.provider(),
            body.model(),
            body.inputs() != null ? body.inputs() : List.of(),
            body.tenantId()
        );
        return ResponseEntity.ok(EmbeddingResponseDto.from(gateway.embed(request)));
    }

    // ══════════════════════════════════════════════════════════
    // GET /api/v1/providers  —  List registered providers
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
            .map(ProviderInfoDto::from)
            .sorted((a, b) -> a.providerId().compareTo(b.providerId()))
            .toList();
    }

    // ══════════════════════════════════════════════════════════
    // GET /api/v1/models  —  Routing table
    // ══════════════════════════════════════════════════════════
    /**
     * Returns the current routing table: aliases, default provider/model, fallbacks.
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
        result.put("defaultModel",    routing.getDefaultModel());
        result.put("aliases",         routing.getAliases());
        result.put("fallbacks",       routing.getFallbacks());
        return result;
    }

    // ══════════════════════════════════════════════════════════
    // GET /api/v1/health  —  Quick gateway health summary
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
     * For full Spring Boot health (including disk, DB, etc.) use /actuator/health instead.
     */
    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        long available = registry.availableCount();
        long total     = registry.size();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status",             available > 0 ? "UP" : "DOWN");
        body.put("application",        "LLMate");
        body.put("availableProviders", available);
        body.put("totalProviders",     total);
        body.put("providers", registry.all().stream()
            .map(a -> Map.of(
                "id",          a.providerId(),
                "name",        a.displayName(),
                "available",   a.isAvailable(),
                "capabilities", a.capabilities().stream().map(Enum::name).sorted().toList()))
            .toList());

        int status = available > 0 ? 200 : 503;
        return ResponseEntity.status(status).body(body);
    }

    // ══════════════════════════════════════════════════════════
    // Error Handlers
    // ══════════════════════════════════════════════════════════

    @ExceptionHandler(LlmNoProviderFoundException.class)
    public ResponseEntity<ErrorDto> handleNoProvider(LlmNoProviderFoundException ex) {
        log.warn("No provider found: {}", ex.getMessage());
        return ResponseEntity.status(400).body(ErrorDto.of(
            "NoProviderFound",
            ex.getMessage(),
            "Check llmate.providers.*.enabled and llmate.routing.aliases in application.properties"
        ));
    }

    @ExceptionHandler(LlmAuthException.class)
    public ResponseEntity<ErrorDto> handleAuth(LlmAuthException ex) {
        log.error("Auth error: {}", ex.getMessage());
        return ResponseEntity.status(401).body(ErrorDto.of(
            "AuthenticationFailed",
            ex.getMessage(),
            "Check your API key: spring.ai." + ex.getProvider() + ".api-key in application.properties"
        ));
    }

    @ExceptionHandler(LlmRateLimitException.class)
    public ResponseEntity<ErrorDto> handleRateLimit(LlmRateLimitException ex) {
        log.warn("Rate limit: {}", ex.getMessage());
        return ResponseEntity.status(429).body(ErrorDto.of(
            "RateLimitExceeded",
            ex.getMessage(),
            "The provider returned HTTP 429. Retry after a short delay, or route to a different provider."
        ));
    }

    @ExceptionHandler(LlmException.class)
    public ResponseEntity<ErrorDto> handleLlmException(LlmException ex) {
        log.error("LLM error: {}", ex.getMessage());
        return ResponseEntity.status(502).body(ErrorDto.of(
            ex.getClass().getSimpleName(),
            ex.getMessage(),
            "The upstream LLM provider returned an error. Check provider status and model name."
        ));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorDto> handleGeneric(Exception ex) {
        log.error("Unexpected error: {}", ex.getMessage(), ex);
        return ResponseEntity.status(500).body(ErrorDto.of(
            "InternalError",
            ex.getMessage() != null ? ex.getMessage() : "An unexpected error occurred"
        ));
    }

    // ══════════════════════════════════════════════════════════
    // Private Helpers
    // ══════════════════════════════════════════════════════════

    private LlmChatRequest toRequest(ChatRequestDto body) {
        List<LlmMessage> messages = body.messages() != null
            ? body.messages().stream().map(ChatMessageDto::toModel).toList()
            : List.of();

        if (messages.isEmpty()) {
            throw new IllegalArgumentException("Request must include at least one message");
        }

        return LlmChatRequest.builder()
            .provider(body.provider())
            .model(body.model())
            .messages(messages)
            .temperature(body.temperature() != null ? body.temperature() : 0.7)
            .maxTokens(body.maxTokens()     != null ? body.maxTokens()    : 1000)
            .tenantId(body.tenantId())
            .build();
    }
}
