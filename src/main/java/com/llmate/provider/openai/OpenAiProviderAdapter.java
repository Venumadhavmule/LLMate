package com.llmate.provider.openai;

import com.llmate.exception.LlmAuthException;
import com.llmate.exception.LlmProviderException;
import com.llmate.exception.LlmRateLimitException;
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
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * LLMate provider adapter for OpenAI.
 *
 * <p>
 * Enabled by setting {@code llmate.providers.openai.enabled=true} in
 * application.properties.
 *
 * <p>
 * Supported models:
 * <ul>
 * <li>Chat: gpt-4o, gpt-4o-mini, gpt-4-turbo, gpt-3.5-turbo, o1, o1-mini</li>
 * <li>Embedding: text-embedding-3-small, text-embedding-3-large,
 * text-embedding-ada-002</li>
 * </ul>
 *
 * <p>
 * Required config:
 * 
 * <pre>
 * llmate.providers.openai.enabled=true
 * spring.ai.openai.api-key=sk-...
 * </pre>
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.openai.enabled", havingValue = "true")
public class OpenAiProviderAdapter implements LlmProviderAdapter {

    private static final Logger log = LoggerFactory.getLogger(OpenAiProviderAdapter.class);

    private final OpenAiChatModel chatModel;
    private final OpenAiEmbeddingModel embeddingModel;
    private final java.util.Optional<org.springframework.ai.openai.OpenAiImageModel> imageModel;
    private final java.util.Optional<org.springframework.ai.openai.OpenAiAudioTranscriptionModel> transcriptionModel;
    private final java.util.Optional<org.springframework.ai.openai.OpenAiAudioSpeechModel> speechModel;
    private final java.util.Optional<org.springframework.ai.openai.OpenAiModerationModel> moderationModel;

    public OpenAiProviderAdapter(
            OpenAiChatModel chatModel,
            OpenAiEmbeddingModel embeddingModel,
            java.util.Optional<org.springframework.ai.openai.OpenAiImageModel> imageModel,
            java.util.Optional<org.springframework.ai.openai.OpenAiAudioTranscriptionModel> transcriptionModel,
            java.util.Optional<org.springframework.ai.openai.OpenAiAudioSpeechModel> speechModel,
            java.util.Optional<org.springframework.ai.openai.OpenAiModerationModel> moderationModel) {
        this.chatModel = chatModel;
        this.embeddingModel = embeddingModel;
        this.imageModel = imageModel;
        this.transcriptionModel = transcriptionModel;
        this.speechModel = speechModel;
        this.moderationModel = moderationModel;
        log.info("LLMate >> OpenAI provider ready");
    }

    @Override
    public String providerId() {
        return "openai";
    }

    @Override
    public String displayName() {
        return "OpenAI";
    }

    @Override
    public Set<LlmCapability> capabilities() {
        return Set.of(
                LlmCapability.CHAT,
                LlmCapability.STREAMING,
                LlmCapability.EMBEDDINGS,
                LlmCapability.TOOL_CALLING,
                LlmCapability.VISION,
                LlmCapability.JSON_MODE,
                LlmCapability.IMAGE_GENERATION,
                LlmCapability.AUDIO_TRANSCRIPTION,
                LlmCapability.AUDIO_TTS,
                LlmCapability.MODERATION,
                LlmCapability.MULTIMODAL);
    }

    // ── Chat ──────────────────────────────────────────────────

    @Override
    public LlmChatResponse chat(LlmChatRequest request) {
        log.debug("OpenAI > chat model={} messages={}", request.model(), request.messages().size());
        try {
            ChatResponse response = chatModel.call(buildPrompt(request));
            LlmChatResponse result = mapResponse(request, response);
            log.debug("OpenAI [OK] chat tokens={}", result.usage().totalTokens());
            return result;
        } catch (Exception ex) {
            throw mapException("openai", ex);
        }
    }

    @Override
    public Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
        log.debug("OpenAI > stream model={}", request.model());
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
                            done = "stop".equalsIgnoreCase(chunk.getResult().getMetadata().getFinishReason());
                        }
                    }
                    return new LlmStreamChunk(streamId, "openai", request.model(), delta, done, null);
                })
                .onErrorMap(ex -> mapException("openai", ex));
    }

    // ── Embeddings ────────────────────────────────────────────

    @Override
    public LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
        log.debug("OpenAI > embed model={} inputs={}", request.model(), request.inputs().size());
        try {
            String model = request.model() != null ? request.model() : "text-embedding-3-small";
            OpenAiEmbeddingOptions opts = OpenAiEmbeddingOptions.builder().model(model).build();
            var response = embeddingModel.call(new EmbeddingRequest(request.inputs(), opts));

            List<float[]> vectors = response.getResults().stream()
                    .map(r -> {
                        var v = r.getOutput();
                        float[] arr = new float[v.length];
                        for (int i = 0; i < v.length; i++)
                            arr[i] = v.length;
                        return arr;
                    }).toList();

            int promptTokens = 0;
            if (response.getMetadata() != null
                    && response.getMetadata().getUsage() != null
                    && response.getMetadata().getUsage().getPromptTokens() != null) {
                promptTokens = response.getMetadata().getUsage().getPromptTokens().intValue();
            }
            log.debug("OpenAI [OK] embed vectors={} dims={}", vectors.size(),
                    vectors.isEmpty() ? 0 : vectors.get(0).length);
            return new LlmEmbeddingResponse("openai", model, vectors, LlmUsage.of(promptTokens, 0));
        } catch (Exception ex) {
            throw mapException("openai", ex);
        }
    }

    // ── Advanced Capabilities ─────────────────────────────────

    @Override
    public LlmImageResponse generateImage(LlmImageRequest request) {
        if (imageModel.isEmpty()) {
            throw new UnsupportedOperationException("OpenAI image generation is not configured");
        }
        try {
            org.springframework.ai.image.ImageOptions options = org.springframework.ai.openai.OpenAiImageOptions
                    .builder()
                    .withModel(request.model() != null ? request.model() : "dall-e-3")
                    .withN(request.n() != null ? request.n() : 1)
                    .withWidth(1024)
                    .withHeight(1024)
                    .build();

            var prompt = new org.springframework.ai.image.ImagePrompt(request.prompt(), options);
            var response = imageModel.get().call(prompt);

            List<LlmImageResponse.GeneratedImage> generated = response.getResults().stream()
                    .map(r -> new LlmImageResponse.GeneratedImage(
                            r.getOutput().getUrl(),
                            r.getOutput().getB64Json(),
                            null))
                    .toList();

            return new LlmImageResponse("openai", request.model(), generated, java.time.Instant.now());
        } catch (Exception ex) {
            throw mapException("openai", ex);
        }
    }

    @Override
    public LlmTranscriptionResponse transcribe(LlmTranscriptionRequest request) {
        if (transcriptionModel.isEmpty()) {
            throw new UnsupportedOperationException("OpenAI audio transcription is not configured");
        }
        try {
            org.springframework.ai.audio.transcription.AudioTranscriptionOptions options = org.springframework.ai.openai.OpenAiAudioTranscriptionOptions
                    .builder()
                    .model(request.model() != null ? request.model() : "whisper-1")
                    .language(request.language())
                    .prompt(request.prompt())
                    .temperature(request.temperature() != null ? request.temperature() : 0.0f)
                    .build();

            var prompt = new org.springframework.ai.audio.transcription.AudioTranscriptionPrompt(
                    request.audioResource(), options);
            var response = transcriptionModel.get().call(prompt);

            return new LlmTranscriptionResponse("openai", request.model(), response.getResult().getOutput(), null, null,
                    null);
        } catch (Exception ex) {
            throw mapException("openai", ex);
        }
    }

    @Override
    public LlmTtsResponse textToSpeech(LlmTtsRequest request) {
        if (speechModel.isEmpty()) {
            throw new UnsupportedOperationException("OpenAI text-to-speech is not configured");
        }
        try {
            org.springframework.ai.openai.OpenAiAudioSpeechOptions options = org.springframework.ai.openai.OpenAiAudioSpeechOptions
                    .builder()
                    .model(request.model() != null ? request.model() : "tts-1")
                    .voice(org.springframework.ai.openai.api.OpenAiAudioApi.SpeechRequest.Voice
                            .valueOf(request.voice() != null ? request.voice() : "ALLOY"))
                    .speed(request.speed() != null ? request.speed() : 1.0f)
                    .build();

            var prompt = new org.springframework.ai.openai.audio.speech.SpeechPrompt(request.input(), options);
            var response = speechModel.get().call(prompt);

            return new LlmTtsResponse("openai", request.model(), response.getResult().getOutput(),
                    request.responseFormat());
        } catch (Exception ex) {
            throw mapException("openai", ex);
        }
    }

    @Override
    public LlmModerationResponse moderate(LlmModerationRequest request) {
        if (moderationModel.isEmpty()) {
            throw new UnsupportedOperationException("OpenAI content moderation is not configured");
        }
        try {
            var prompt = new org.springframework.ai.moderation.ModerationPrompt(request.input());
            var response = moderationModel.get().call(prompt);

            boolean flagged = false;
            var modOutput = response.getResult().getOutput();
            if (modOutput != null && modOutput.getResults() != null && !modOutput.getResults().isEmpty()) {
                var firstHit = modOutput.getResults().get(0);
                if (firstHit != null) {
                    flagged = firstHit.isFlagged();
                }
            }

            return new LlmModerationResponse(
                    "openai",
                    request.model(),
                    flagged,
                    java.util.Collections.emptyMap(),
                    java.util.Collections.emptyMap());
        } catch (Exception ex) {
            throw mapException("openai", ex);
        }
    }

    // ── Private Helpers ───────────────────────────────────────

    private Prompt buildPrompt(LlmChatRequest req) {
        List<Message> msgs = new ArrayList<>();
        for (LlmMessage m : req.messages()) {
            msgs.add(switch (m.role()) {
                case SYSTEM -> new SystemMessage(m.content());
                case ASSISTANT -> new AssistantMessage(m.content());
                default -> new UserMessage(m.content());
            });
        }
        OpenAiChatOptions.Builder opts = OpenAiChatOptions.builder().model(req.model());
        if (req.temperature() != null)
            opts.temperature((double) req.temperature());
        if (req.maxTokens() != null)
            opts.maxTokens(req.maxTokens());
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
            int c = u.getTotalTokens() != null ? u.getCompletionTokens().intValue() : 0;
            usage = LlmUsage.of(p, c);
        }
        return new LlmChatResponse(UUID.randomUUID().toString(), "openai", req.model(),
                List.of(new LlmChoice(0, LlmMessage.assistant(content), finishReason)),
                usage, Instant.now());
    }

    private LlmProviderException mapException(String provider, Throwable ex) {
        String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        if (msg.contains("401") || msg.contains("Unauthorized") || msg.contains("invalid_api_key")) {
            return new LlmAuthException(provider);
        }
        if (msg.contains("429") || msg.contains("rate_limit") || msg.contains("quota")) {
            return new LlmRateLimitException(provider, msg);
        }
        return new LlmProviderException(provider, msg, ex);
    }
}
