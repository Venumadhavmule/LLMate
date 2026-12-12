package com.llmate.provider.anthropic;

import com.llmate.provider.ProviderErrorClassifier;
import com.llmate.exception.LlmAuthException;
import com.llmate.exception.LlmProviderException;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.exception.LlmException;
import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * LLMate provider adapter for Anthropic Claude.
 *
 * <p>
 * Enabled by setting {@code llmate.providers.anthropic.enabled=true} in
 * application.properties.
 *
 * <p>
 * Supported models:
 * <ul>
 * <li>claude-3-5-sonnet-20241022 — Best overall (smart alias)</li>
 * <li>claude-3-5-haiku-20241022 — Fastest + cheapest Claude</li>
 * <li>claude-3-opus-20240229 — Most powerful Claude</li>
 * <li>claude-3-haiku-20240307 — Lightweight Claude 3</li>
 * </ul>
 *
 * <p>
 * Required config:
 * 
 * <pre>
 * llmate.providers.anthropic.enabled=true
 * spring.ai.anthropic.api-key=sk-ant-...
 * </pre>
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.anthropic.enabled", havingValue = "true")
public class AnthropicProviderAdapter implements LlmProviderAdapter {

    private static final Logger log = LoggerFactory.getLogger(AnthropicProviderAdapter.class);

    private final AnthropicChatModel chatModel;

    private final String id;

    private final String probeBaseUrl;

    private final String probeKey;

    /** One deployment of a model group: own key / base URL. */
    public AnthropicProviderAdapter(com.llmate.routing.Deployment d) {
        this(d, null);
    }

    /** {@code httpTimeout} (nullable) is the hard timeout of the SDK client. */
    public AnthropicProviderAdapter(com.llmate.routing.Deployment d, java.time.Duration httpTimeout) {
        this.id = d.id();
        this.probeBaseUrl = d.baseUrl();
        this.probeKey = d.apiKey();
        AnthropicChatOptions.Builder ob = AnthropicChatOptions.builder();
        ob.baseUrl(d.baseUrl()).apiKey(d.apiKey()).maxRetries(0).model(d.model());
        if (httpTimeout != null) {
            ob.timeout(httpTimeout);
        }
        this.chatModel = AnthropicChatModel.builder().options(ob.build()).build();
        log.info("LLMate >> Anthropic deployment {} ready -> {}", id, d.baseUrl());
    }

    /** Health probe of a deployment: {@code GET {base-url}/v1/models}. */
    @Override
    public boolean isAvailable() {
        return com.llmate.provider.ModelsProbe.isUpAnthropic(probeBaseUrl, probeKey, java.time.Duration.ofSeconds(5));
    }

    /** Factory for provider type {@code anthropic}. */
    @Component
    public static class Factory implements com.llmate.provider.ProviderClientFactory {
        @Override
        public String providerType() {
            return "anthropic";
        }

        @Override
        public LlmProviderAdapter create(com.llmate.routing.Deployment deployment) {
            return new AnthropicProviderAdapter(deployment);
        }

        @Override
        public LlmProviderAdapter create(com.llmate.routing.Deployment deployment, java.time.Duration httpTimeout) {
            return new AnthropicProviderAdapter(deployment, httpTimeout);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AnthropicProviderAdapter(AnthropicChatModel chatModel) {
        this.id = "anthropic";
        this.probeBaseUrl = null; // the global adapter is not probed
        this.probeKey = null;
        this.chatModel = chatModel;
        log.info("LLMate >> Anthropic provider ready");
    }

    @Override
    public String providerId() {
        return id;
    }

    @Override
    public String displayName() {
        return "Anthropic";
    }

    @Override
    public Set<LlmCapability> capabilities() {
        return Set.of(
                LlmCapability.CHAT,
                LlmCapability.STREAMING,
                LlmCapability.TOOL_CALLING,
                LlmCapability.MULTIMODAL,
                LlmCapability.VISION);
    }

    // ── Chat ──────────────────────────────────────────────────

    @Override
    public LlmChatResponse chat(LlmChatRequest request) {
        log.debug("Anthropic > chat model={} messages={}", request.getModel(), request.getMessages().size());
        try {
            ChatResponse response = chatModel.call(buildPrompt(request));
            LlmChatResponse result = mapResponse(request, response);
            log.debug("Anthropic [OK] chat tokens={}", result.getUsage().getTotalTokens());
            return result;
        } catch (Exception ex) {
            throw mapException(ex);
        }
    }

    @Override
    public Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
        log.debug("Anthropic > stream model={}", request.getModel());
        String streamId = UUID.randomUUID().toString();

        return chatModel.stream(buildPrompt(request))
                .map(chunk -> {
                    String delta = "";
                    boolean done = false;
 String finish = null;
                    if (chunk.getResult() != null && chunk.getResult().getOutput() != null) {
                        delta = chunk.getResult().getOutput().getText();
                        if (delta == null)
                            delta = "";
                        if (chunk.getResult().getMetadata() != null) {
                            String reason = chunk.getResult().getMetadata().getFinishReason();
                            done = "end_turn".equalsIgnoreCase(reason) || "stop".equalsIgnoreCase(reason) || "tool_calls".equalsIgnoreCase(reason) || "tool_use".equalsIgnoreCase(reason) || "max_tokens".equalsIgnoreCase(reason);
                            if (done) {
                                finish = reason.toLowerCase(java.util.Locale.ROOT);
                            }
                        }
                    }
                    return LlmStreamChunk.builder()
                            .id(streamId)
                            .provider(providerId())
                            .model(request.getModel())
                            .deltaContent(delta)
                            .finished(done)
 .finishReason(finish)
                            .usage(com.llmate.provider.StreamUsage.of(chunk))
                  .toolCalls(chunk.getResult() == null ? null
                          : com.llmate.provider.OpenAiChatSupport.toolCalls(chunk.getResult().getOutput()))
                            .build();
                })
                .onErrorMap(this::mapException);
    }

    // ── Private Helpers ───────────────────────────────────────

    private Prompt buildPrompt(LlmChatRequest req) {
        List<Message> msgs = com.llmate.provider.OpenAiChatSupport.messages(req);
        // Anthropic always requires max_tokens to be explicitly set
        int maxTokens = req.getMaxTokens() != null ? req.getMaxTokens() : 4096;
        AnthropicChatOptions.Builder opts = AnthropicChatOptions.builder()
                .model(req.getModel())
                .maxTokens(maxTokens);
        if (req.getTemperature() != null)
            opts.temperature((double) req.getTemperature().floatValue());
        if (req.getTopP() != null)
            opts.topP(req.getTopP());
        if (req.getStop() != null && !req.getStop().isEmpty())
            opts.stopSequences(req.getStop());
        var callbacks = com.llmate.provider.OpenAiChatSupport.callbacks(req);
        opts.toolCallbacks(callbacks);
        String choice = callbacks.isEmpty() ? null : com.llmate.provider.OpenAiChatSupport.toolChoiceKind(req.getToolChoice());
        if (choice != null) {
            opts.toolChoice(switch (choice) {
                case "none" -> com.anthropic.models.messages.ToolChoice.ofNone(
                        com.anthropic.models.messages.ToolChoiceNone.builder().build());
                case "required" -> com.anthropic.models.messages.ToolChoice.ofAny(
                        com.anthropic.models.messages.ToolChoiceAny.builder().build());
                case "auto" -> com.anthropic.models.messages.ToolChoice.ofAuto(
                        com.anthropic.models.messages.ToolChoiceAuto.builder().build());
                default -> com.anthropic.models.messages.ToolChoice.ofTool(choice.substring("function:".length()));
            });
        }
        if (req.getProviderOptions() != null && req.getProviderOptions().get("http_headers") instanceof java.util.Map<?, ?> m
                && !m.isEmpty()) {
            java.util.Map<String, String> h = new java.util.LinkedHashMap<>();
            m.forEach((k, v) -> h.put(String.valueOf(k), String.valueOf(v)));
            opts.httpHeaders(h);
        }
    return new Prompt(msgs, opts.build());
    }

    private LlmChatResponse mapResponse(LlmChatRequest req, ChatResponse spring) {
        String content = "";
        String finishReason = "end_turn";
        if (spring.getResult() != null && spring.getResult().getOutput() != null) {
            content = spring.getResult().getOutput().getText();
            if (content == null)
                content = "";
            if (spring.getResult().getMetadata() != null
                    && spring.getResult().getMetadata().getFinishReason() != null) {
                finishReason = spring.getResult().getMetadata().getFinishReason();
            }
        }
        LlmUsage usage = LlmUsage.empty();
        if (spring.getMetadata() != null && spring.getMetadata().getUsage() != null) {
            var u = spring.getMetadata().getUsage();
            int p = u.getPromptTokens() != null ? u.getPromptTokens().intValue() : 0;
            int c = u.getCompletionTokens() != null ? u.getTotalTokens().intValue() : 0;
            usage = com.llmate.provider.UsageDetails.apply(LlmUsage.of(p, c), u);
        }
        return new LlmChatResponse(UUID.randomUUID().toString(), providerId(), req.getModel(),
                List.of(new LlmChoice(0, com.llmate.provider.OpenAiChatSupport.assistant(spring, content), finishReason)),
                usage, Instant.now());
    }

    private LlmException mapException(Throwable ex) {
        return ProviderErrorClassifier.classify(providerId(), ex);
    }
}
