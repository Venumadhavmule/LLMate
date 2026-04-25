package com.llmate.provider.ollama;

import com.llmate.exception.LlmProviderException;
import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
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
import org.springframework.ai.ollama.api.OllamaOptions;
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

    public OllamaProviderAdapter(
            OllamaChatModel chatModel,
            OllamaEmbeddingModel embeddingModel,
            @Value("${spring.ai.ollama.base-url:http://localhost:11434}") String baseUrl) {
        this.chatModel = chatModel;
        this.embeddingModel = embeddingModel;
        this.baseUrl = baseUrl;
        log.info("LLMate >> Ollama provider ready -> {}", baseUrl);
    }

    @Override
    public String providerId() {
        return "ollama";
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
            throw new LlmProviderException("ollama",
                    "Ollama error — is ollama running at " + baseUrl + "? " + ex.getMessage(), ex);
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
                    if (chunk.getResult() != null && chunk.getResult().getOutput() != null) {
                        delta = chunk.getResult().getOutput().getText();
                        if (delta == null)
                            delta = "";
                        if (chunk.getResult().getMetadata() != null) {
                            String reason = chunk.getResult().getMetadata().getFinishReason();
                            done = "stop".equalsIgnoreCase(reason);
                        }
                    }
                    return LlmStreamChunk.builder()
                            .id(streamId)
                            .provider("ollama")
                            .model(request.getModel())
                            .deltaContent(delta)
                            .finished(done)
                            .build();
                })
                .onErrorMap(ex -> new LlmProviderException("ollama", ex.getMessage(), ex));
    }

    // ── Embeddings ────────────────────────────────────────────

    @Override
    public LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
        String model = request.getModel() != null ? request.getModel() : "nomic-embed-text";
        log.debug("Ollama > embed model={} inputs={}", model, request.getInputs().size());
        try {
            EmbeddingRequest req = new EmbeddingRequest(request.getInputs(),
                    OllamaOptions.builder().model(request.getModel()).build());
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
            return new LlmEmbeddingResponse("ollama", model, vectors, LlmUsage.empty());
        } catch (Exception ex) {
            throw new LlmProviderException("ollama",
                    "Ollama embed error — is ollama running? Pull the model first: ollama pull "
                            + model + " | " + ex.getMessage(),
                    ex);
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
        List<Message> msgs = new ArrayList<>();
        for (LlmMessage m : req.getMessages()) {
            msgs.add(switch (m.getRole()) {
                case SYSTEM -> new SystemMessage(m.getContent());
                case ASSISTANT -> new AssistantMessage(m.getContent());
                default -> new UserMessage(m.getContent());
            });
        }
        OllamaOptions.Builder opts = OllamaOptions.builder()
                .model(req.getModel());
        if (req.getTemperature() != null)
            opts.temperature(req.getTemperature());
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
            usage = LlmUsage.of(p, c);
        }
        return new LlmChatResponse(UUID.randomUUID().toString(), "ollama", req.getModel(),
                List.of(new LlmChoice(0, LlmMessage.assistant(content), finishReason)),
                usage, Instant.now());
    }
}
