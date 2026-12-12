package com.llmate.provider.ollama;

import com.llmate.exception.LlmProviderException;
import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderErrorClassifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.OllamaEmbeddingModel;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * LLMate provider adapter for Ollama — run LLMs locally for FREE.
 *
 * <p>
 * Enabled by setting {@code llmate.providers.ollama.enabled=true} in
 * application.properties.
 *
 * <p>
 * Setup:
 * <ol>
 * <li>Install Ollama: https://ollama.ai/download</li>
 * <li>Start the server: {@code ollama serve}</li>
 * <li>Pull models: {@code ollama pull llama3.2}</li>
 * <li>Set {@code llmate.providers.ollama.enabled=true}</li>
 * </ol>
 *
 * <p>
 * Popular models:
 * <ul>
 * <li>llama3.2 — Meta Llama 3.2 3B (fast, great for quick tasks)</li>
 * <li>llama3.2:7b — Meta Llama 3.2 7B (better quality)</li>
 * <li>mistral — Mistral 7B (good at instruction following)</li>
 * <li>phi3 — Microsoft Phi-3 (small but surprisingly capable)</li>
 * <li>gemma2 — Google Gemma 2 (strong reasoning)</li>
 * <li>codellama — Code-focused Llama (coding tasks)</li>
 * <li>nomic-embed-text — Embeddings model (for /api/v1/embed)</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.ollama.enabled", havingValue = "true")
public class OllamaProviderAdapter implements LlmProviderAdapter {

    private static final Logger log = LoggerFactory.getLogger(OllamaProviderAdapter.class);

    private final OllamaChatModel chatModel;
    private final OllamaEmbeddingModel embeddingModel;
    private final String baseUrl;

    private final String id;

    /** One deployment of a model group: own Ollama server (base URL); no API key. */
    public OllamaProviderAdapter(com.llmate.routing.Deployment d) {
        this(d, null);
    }

    /** {@code httpTimeout} (nullable) is the hard timeout of the blocking and the streaming HTTP clients. */
    public OllamaProviderAdapter(com.llmate.routing.Deployment d, java.time.Duration httpTimeout) {
        this.id = d.id();
        this.baseUrl = d.baseUrl();
        var ab = org.springframework.ai.ollama.api.OllamaApi.builder().baseUrl(d.baseUrl());
        if (httpTimeout != null) {
            ab.restClientBuilder(com.llmate.provider.HttpTimeouts.restClient(httpTimeout))
                    .webClientBuilder(com.llmate.provider.HttpTimeouts.webClient(httpTimeout));
        }
        org.springframework.ai.ollama.api.OllamaApi api = ab.build();
        this.chatModel = OllamaChatModel.builder().ollamaApi(api)
                // The router owns retries: no retry underneath it.
                .retryTemplate(new org.springframework.core.retry.RetryTemplate(org.springframework.core.retry.RetryPolicy.withMaxRetries(0)))
                .options(org.springframework.ai.ollama.api.OllamaChatOptions.builder().model(d.model()).build())
                .build();
        this.embeddingModel = OllamaEmbeddingModel.builder().ollamaApi(api).build();
        log.info("LLMate >> Ollama deployment {} ready -> {}", id, baseUrl);
    }

    /** Factory for provider type {@code ollama}. */
    @org.springframework.stereotype.Component
    public static class Factory implements com.llmate.provider.ProviderClientFactory {
        @Override
        public String providerType() {
            return "ollama";
        }

        @Override
        public LlmProviderAdapter create(com.llmate.routing.Deployment deployment) {
            return new OllamaProviderAdapter(deployment);
        }

        @Override
        public LlmProviderAdapter create(com.llmate.routing.Deployment deployment, java.time.Duration httpTimeout) {
            return new OllamaProviderAdapter(deployment, httpTimeout);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    public OllamaProviderAdapter(
            OllamaChatModel chatModel,
            OllamaEmbeddingModel embeddingModel,
            @Value("${spring.ai.ollama.base-url:http://localhost:11434}") String baseUrl) {
        this.id = "ollama";
        this.chatModel = chatModel;
        this.embeddingModel = embeddingModel;
        this.baseUrl = baseUrl;
        log.info("LLMate >> Ollama provider ready -> {}", baseUrl);
    }

    @Override
    public String providerId() {
        return id;
    }

    @Override
    public String displayName() {
        return "Ollama (local)";
    }

    @Override
    public Set<LlmCapability> capabilities() {
        return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING, LlmCapability.EMBEDDINGS);
    }

    // ── Chat ──────────────────────────────────────────────────

    @Override
    public LlmChatResponse chat(LlmChatRequest request) {
        log.debug("Ollama > chat model={} messages={}", request.getModel(), request.getMessages().size());
        try {
            ChatResponse response = chatModel.call(buildPrompt(request));
            return mapResponse(request, response);
        } catch (Exception ex) {
            log.error("Ollama chat error: {}", ex.getMessage());
            throw ProviderErrorClassifier.classify(providerId(), ex);
        }
    }

    @Override
    public Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
        log.debug("Ollama > stream model={}", request.getModel());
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
                            done = "stop".equalsIgnoreCase(reason) || "tool_calls".equalsIgnoreCase(reason) || "tool_use".equalsIgnoreCase(reason) || "length".equalsIgnoreCase(reason);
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
                .onErrorMap(ex -> new LlmProviderException(providerId(), ex.getMessage(), ex));
    }

    // ── Embeddings ────────────────────────────────────────────

    @Override
    public LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
        String model = request.getModel() != null ? request.getModel() : "nomic-embed-text";
        log.debug("Ollama > embed model={} inputs={}", model, request.getInputs().size());
        try {
            EmbeddingRequest req = new EmbeddingRequest(request.getInputs(),
                    org.springframework.ai.ollama.api.OllamaEmbeddingOptions.builder().model(request.getModel()).build());
            var response = embeddingModel.call(req);

            List<float[]> vectors = response.getResults().stream()
                    .map(r -> {
                        var v = r.getOutput();
                        float[] arr = new float[v.length];
                        for (int i = 0; i < v.length; i++)
                            arr[i] = v.length;
                        return arr;
                    }).toList();

            log.debug("Ollama [OK] embed vectors={}", vectors.size());
            return new LlmEmbeddingResponse(providerId(), model, vectors, LlmUsage.empty());
        } catch (Exception ex) {
            log.warn("Ollama embed failed (is ollama running? pull the model first: ollama pull {})", model);
            throw ProviderErrorClassifier.classify(providerId(), ex);
        }
    }

    // ── Health ────────────────────────────────────────────────

    @Override
    public boolean isAvailable() {
        try {
            var conn = URI.create(baseUrl).toURL().openConnection();
            conn.setConnectTimeout(2000);
            conn.connect();
            return true;
        } catch (Exception e) {
            log.debug("Ollama not reachable at {}: {}", baseUrl, e.getMessage());
            return false;
        }
    }

    // ── Private Helpers ───────────────────────────────────────

    private Prompt buildPrompt(LlmChatRequest req) {
        List<Message> msgs = com.llmate.provider.OpenAiChatSupport.messages(req);
        OllamaChatOptions.Builder opts = OllamaChatOptions.builder()
                .model(req.getModel());
        if (req.getTemperature() != null)
            opts.temperature(req.getTemperature());
        if (req.getTopP() != null)
            opts.topP(req.getTopP());
        if (req.getStop() != null && !req.getStop().isEmpty())
            opts.stop(req.getStop());
        if (req.getSeed() != null)
            opts.seed(req.getSeed());
        opts.toolCallbacks(com.llmate.provider.OpenAiChatSupport.callbacks(req));
    return new Prompt(msgs, opts.build());
    }

    private LlmChatResponse mapResponse(LlmChatRequest req, ChatResponse spring) {
        String content = "";
        String finishReason = "stop";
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
            int c = u.getCompletionTokens() != null ? u.getCompletionTokens().intValue() : 0;
            usage = com.llmate.provider.UsageDetails.apply(LlmUsage.of(p, c), u);
        }
        return new LlmChatResponse(UUID.randomUUID().toString(), providerId(), req.getModel(),
                List.of(new LlmChoice(0, com.llmate.provider.OpenAiChatSupport.assistant(spring, content), finishReason)),
                usage, Instant.now());
    }
}
