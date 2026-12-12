package com.llmate.provider.openai;

import com.llmate.provider.ProviderErrorClassifier;
import com.llmate.exception.LlmAuthException;
import com.llmate.exception.LlmException;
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
    /** Multipart audio client: translation on the global adapter (with its transcription model); transcription and translation on deployments. */
    private final OpenAiAudioTranslator translator;
    private final java.util.Optional<org.springframework.ai.openai.OpenAiAudioSpeechModel> speechModel;
    private final java.util.Optional<org.springframework.ai.openai.OpenAiModerationModel> moderationModel;

    private final String id;
    private String probeBaseUrl;
    /** Global adapter only: Spring AI's base URL (without {@code /v1}) and key, used for image moderation. */
    private String globalBaseUrl;
    private String globalKey;
    private String probeKey;

    /** One deployment of a model group: own key / base URL, chat, embeddings, transcription / translation, moderation (no image / speech). */
    public OpenAiProviderAdapter(com.llmate.routing.Deployment d) {
        this(d, null);
    }

    /** As above; {@code httpTimeout} (nullable) is the hard timeout of the SDK client (closes the connection). */
    public OpenAiProviderAdapter(com.llmate.routing.Deployment d, java.time.Duration httpTimeout) {
        this.id = d.id();
        this.probeBaseUrl = d.baseUrl();
        this.probeKey = d.apiKey();
        var chatOpts = OpenAiChatOptions.builder().baseUrl(d.baseUrl()).apiKey(d.apiKey()).maxRetries(0)
                .model(d.model()).temperature(0.7);
        var embOpts = OpenAiEmbeddingOptions.builder().baseUrl(d.baseUrl()).apiKey(d.apiKey()).maxRetries(0);
        if (httpTimeout != null) {
            chatOpts.timeout(httpTimeout);
            embOpts.timeout(httpTimeout);
        }
        this.chatModel = OpenAiChatModel.builder().options(chatOpts.build()).build();
        this.embeddingModel = OpenAiEmbeddingModel.builder().options(embOpts.build()).build();
        this.imageModel = java.util.Optional.empty();
        this.transcriptionModel = java.util.Optional.empty();
        // audio over the deployment's own base URL / key (LiteLLM sends model-list audio calls to the entry's api_base)
        this.translator = new OpenAiAudioTranslator(d.baseUrl() == null || d.baseUrl().isBlank()
                ? "https://api.openai.com/v1" : d.baseUrl(), d.apiKey(), httpTimeout, d.id());
        this.speechModel = java.util.Optional.empty();
        this.moderationModel = java.util.Optional.empty();
        log.info("LLMate >> OpenAI deployment {} ready -> {}", id, d.baseUrl());
    }

    /** Deployment adapters probe {@code GET {base-url}/models}; the global adapter keeps the default (available). */
    @Override
    public boolean isAvailable() {
        return com.llmate.provider.ModelsProbe.isUp(probeBaseUrl, probeKey, java.time.Duration.ofSeconds(5));
    }

    /** Factory for provider type {@code openai}. */
    @Component
    public static class Factory implements com.llmate.provider.ProviderClientFactory {
        @Override
        public String providerType() {
            return "openai";
        }

        @Override
        public LlmProviderAdapter create(com.llmate.routing.Deployment deployment) {
            return new OpenAiProviderAdapter(deployment);
        }

        @Override
        public LlmProviderAdapter create(com.llmate.routing.Deployment deployment, java.time.Duration httpTimeout) {
            return new OpenAiProviderAdapter(deployment, httpTimeout);
        }
    }

    /** Global adapter without audio translation (tests and callers that do not wire a base URL). */
    public OpenAiProviderAdapter(
            OpenAiChatModel chatModel,
            OpenAiEmbeddingModel embeddingModel,
            java.util.Optional<org.springframework.ai.openai.OpenAiImageModel> imageModel,
            java.util.Optional<org.springframework.ai.openai.OpenAiAudioTranscriptionModel> transcriptionModel,
            java.util.Optional<org.springframework.ai.openai.OpenAiAudioSpeechModel> speechModel,
            java.util.Optional<org.springframework.ai.openai.OpenAiModerationModel> moderationModel) {
        this(chatModel, embeddingModel, imageModel, transcriptionModel, speechModel, moderationModel, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public OpenAiProviderAdapter(
            OpenAiChatModel chatModel,
            OpenAiEmbeddingModel embeddingModel,
            java.util.Optional<org.springframework.ai.openai.OpenAiImageModel> imageModel,
            java.util.Optional<org.springframework.ai.openai.OpenAiAudioTranscriptionModel> transcriptionModel,
            java.util.Optional<org.springframework.ai.openai.OpenAiAudioSpeechModel> speechModel,
            java.util.Optional<org.springframework.ai.openai.OpenAiModerationModel> moderationModel,
            @org.springframework.beans.factory.annotation.Value("${spring.ai.openai.base-url:https://api.openai.com}") String baseUrl,
            @org.springframework.beans.factory.annotation.Value("${spring.ai.openai.api-key:}") String apiKey) {
        this.id = "openai";
        this.chatModel = chatModel;
        this.embeddingModel = embeddingModel;
        this.imageModel = imageModel;
        this.transcriptionModel = transcriptionModel;
        this.translator = transcriptionModel.isPresent() && baseUrl != null
                ? new OpenAiAudioTranslator(baseUrl, apiKey, null) : null;
        this.speechModel = speechModel;
        this.moderationModel = moderationModel;
        this.globalBaseUrl = baseUrl;
        this.globalKey = apiKey;
        log.info("LLMate >> OpenAI provider ready");
    }

    @Override
    public String providerId() {
        return id;
    }

    @Override
    public String displayName() {
        return "OpenAI";
    }

    @Override
    public Set<LlmCapability> capabilities() {
        java.util.EnumSet<LlmCapability> caps = java.util.EnumSet.of(
                LlmCapability.CHAT,
                LlmCapability.STREAMING,
                LlmCapability.EMBEDDINGS,
                LlmCapability.TOOL_CALLING,
                LlmCapability.VISION,
                LlmCapability.JSON_MODE,
                LlmCapability.MULTIMODAL);
        // only what is actually wired (a model-list deployment has no image / audio / moderation models)
        if (imageModel.isPresent()) {
            caps.add(LlmCapability.IMAGE_GENERATION);
        }
        if (transcriptionModel.isPresent() || translator != null) {
            caps.add(LlmCapability.AUDIO_TRANSCRIPTION);
        }
        if (speechModel.isPresent()) {
            caps.add(LlmCapability.AUDIO_TTS);
        }
        if (moderationModel.isPresent() || probeBaseUrl != null) {
            caps.add(LlmCapability.MODERATION); // deployments moderate over their base URL (moderateWire)
        }
        return caps;
    }

    // ── Chat ──────────────────────────────────────────────────

    @Override
    public LlmChatResponse chat(LlmChatRequest request) {
        log.debug("OpenAI > chat model={} messages={}", request.getModel(), request.getMessages().size());
        try {
            ChatResponse response = chatModel.call(buildPrompt(request));
            LlmChatResponse result = mapResponse(request, response);
            log.debug("OpenAI [OK] chat tokens={}", result.getUsage().getTotalTokens());
            return result;
        } catch (Exception ex) {
            throw mapException(providerId(), ex);
        }
    }

    @Override
    public Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
        log.debug("OpenAI > stream model={}", request.getModel());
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
                            done = "stop".equalsIgnoreCase(chunk.getResult().getMetadata().getFinishReason())
                      || "tool_calls".equalsIgnoreCase(chunk.getResult().getMetadata().getFinishReason());
                        }
                    }
                    return LlmStreamChunk.builder()
                            .id(streamId)
                            .provider(providerId())
                            .model(request.getModel())
                            .deltaContent(delta)
                            .finished(done)
                            .usage(com.llmate.provider.StreamUsage.of(chunk))
                  .toolCalls(chunk.getResult() == null ? null
                          : com.llmate.provider.OpenAiChatSupport.toolCalls(chunk.getResult().getOutput()))
                            .build();
                })
                .onErrorMap(ex -> mapException(providerId(), ex));
    }

    // ── Embeddings ────────────────────────────────────────────

    @Override
    public LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
        log.debug("OpenAI > embed model={} inputs={}", request.getModel(), request.getInputs().size());
        try {
            OpenAiEmbeddingOptions options = OpenAiEmbeddingOptions.builder()
                    .model(request.getModel() != null ? request.getModel() : "text-embedding-3-small")
                    .dimensions(request.getDimensions()).user(request.getUser())
                    .build();
            EmbeddingRequest req = new EmbeddingRequest(request.getInputs(), options);
            var response = embeddingModel.call(req);

            List<float[]> vectors = response.getResults().stream()
                    .map(r -> {
                        var v = r.getOutput();
                        float[] arr = new float[v.length];
                        for (int i = 0; i < v.length; i++)
                            arr[i] = v[i]; // Corrected from v.length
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
            return new LlmEmbeddingResponse(providerId(), request.getModel(), vectors, LlmUsage.of(promptTokens, 0));
        } catch (Exception ex) {
            throw mapException(providerId(), ex);
        }
    }

    // ── Advanced Capabilities ─────────────────────────────────

    /**
     * Spring AI image options of a request: only what the caller sent is set (size {@code WxH}, quality, style,
     * {@code response_format}, {@code user}), nothing is invented, as {@code gpt-image-1} rejects dall-e values.
     */
    public static org.springframework.ai.openai.OpenAiImageOptions imageOptions(LlmImageRequest request, String defaultModel) {
        var b = org.springframework.ai.openai.OpenAiImageOptions.builder()
                .model(request.getModel() != null ? request.getModel() : defaultModel)
                .n(request.getN() != null ? request.getN() : 1);
        if (request.getSize() != null && request.getSize().matches("\\d+x\\d+")) {
            String[] wh = request.getSize().split("x");
            b.width(Integer.parseInt(wh[0])).height(Integer.parseInt(wh[1]));
        }
        if (request.getQuality() != null) {
            b.quality(request.getQuality());
        }
        if (request.getStyle() != null) {
            b.style(request.getStyle());
        }
        var o = request.getOptions() == null ? java.util.Map.<String, Object>of() : request.getOptions();
        if (o.get("response_format") instanceof String rf) {
            b.responseFormat(rf);
        }
        if (o.get("user") instanceof String u) {
            b.user(u);
        }
        return b.build();
    }

    @Override
    public LlmImageResponse generateImage(LlmImageRequest request) {
        if (imageModel.isEmpty()) {
            throw new UnsupportedOperationException("OpenAI image generation is not configured");
        }
        try {
            var options = imageOptions(request, "dall-e-3");

            var prompt = new org.springframework.ai.image.ImagePrompt(request.getPrompt(), options);
            var response = imageModel.get().call(prompt);

            List<LlmImageResponse.GeneratedImage> images = response.getResults().stream()
                    .map(gen -> new LlmImageResponse.GeneratedImage(gen.getOutput().getUrl(),
                            gen.getOutput().getB64Json(),
                            null))
                    .toList();

            return new LlmImageResponse(providerId(), request.getModel(), images, java.time.Instant.now());
        } catch (Exception ex) {
            throw mapException(providerId(), ex);
        }
    }

    @Override
    public LlmTranscriptionResponse transcribe(LlmTranscriptionRequest request) {
        if (transcriptionModel.isEmpty() && translator != null) {
            log.debug("OpenAI > transcribe (multipart) model={}", request.getModel());
            try {
                return translator.transcribe(request);
            } catch (LlmException ex) {
                throw ex;
            } catch (Exception ex) {
                throw mapException(providerId(), ex);
            }
        }
        if (transcriptionModel.isEmpty()) {
            throw new UnsupportedOperationException("OpenAI audio transcription is not configured");
        }
        log.debug("OpenAI > transcribe model={}", request.getModel());
        try {
            var opts = org.springframework.ai.openai.OpenAiAudioTranscriptionOptions.builder()
                    .model(request.getModel() != null ? request.getModel() : "whisper-1");
            if (request.getLanguage() != null)
                opts.language(request.getLanguage());
            if (request.getPrompt() != null)
                opts.prompt(request.getPrompt());
            if (request.getTemperature() != null)
                opts.temperature(request.getTemperature().floatValue());
            String model = request.getModel() != null ? request.getModel() : "whisper-1";
            if (wantsVerbose(model, request.getResponseFormat())) {
                // whisper answers verbose_json with the audio duration, which prices the call per second
                opts.responseFormat(com.openai.models.audio.AudioResponseFormat.VERBOSE_JSON);
            }

            org.springframework.ai.audio.transcription.AudioTranscriptionPrompt prompt = new org.springframework.ai.audio.transcription.AudioTranscriptionPrompt(
                    request.getAudioResource(), opts.build());

            var response = transcriptionModel.get().call(prompt);
            Double duration = null;
            String language = null;
            LlmTranscriptionResponse.TokenUsage tokens = null;
            if (response.getMetadata() instanceof org.springframework.ai.openai.metadata.OpenAiAudioTranscriptionResponseMetadata m) {
                duration = m.getDuration();
                language = m.getLanguage();
                tokens = TranscriptionUsage.of(m.getNativeUsage());
            }
            return new LlmTranscriptionResponse(providerId(), request.getModel(), response.getResult().getOutput(), language,
                    duration, null, tokens);
        } catch (Exception ex) {
            throw mapException(providerId(), ex);
        }
    }

    /** Audio translation to English text ({@code /audio/translations}); unsupported without the global transcription model. */
    @Override
    public LlmTranscriptionResponse translate(LlmTranscriptionRequest request) {
        if (translator == null) {
            throw new UnsupportedOperationException("OpenAI audio translation is not configured");
        }
        log.debug("OpenAI > translate model={}", request.getModel());
        try {
            return translator.translate(request);
        } catch (LlmException ex) {
            throw ex;
        } catch (Exception ex) {
            throw mapException(providerId(), ex);
        }
    }

    /** whisper models accept verbose_json (text + duration); gpt-4o-transcribe models only json / text. */
    static boolean wantsVerbose(String model, String responseFormat) {
        return model.toLowerCase(java.util.Locale.ROOT).startsWith("whisper")
                && (responseFormat == null || "json".equals(responseFormat) || "verbose_json".equals(responseFormat));
    }

    @Override
    public LlmTtsResponse textToSpeech(LlmTtsRequest request) {
        if (speechModel.isEmpty()) {
            throw new UnsupportedOperationException("OpenAI text-to-speech is not configured");
        }
        log.debug("OpenAI > tts model={}", request.getModel());
        try {
            var opts = org.springframework.ai.openai.OpenAiAudioSpeechOptions.builder()
                    .model(request.getModel() != null ? request.getModel() : "tts-1");
            if (request.getVoice() != null)
                opts.voice(org.springframework.ai.openai.OpenAiAudioSpeechOptions.Voice
                        .valueOf(request.getVoice().toUpperCase())); // Changed to
            // toUpperCase()
            if (request.getSpeed() != null)
                opts.speed(request.getSpeed().doubleValue());
            if (request.getInstructions() != null)
                opts.instructions(request.getInstructions());
            if (request.getResponseFormat() != null)
                opts.responseFormat(request.getResponseFormat());

            var prompt = new org.springframework.ai.audio.tts.TextToSpeechPrompt(request.getInput(), opts.build());
            var response = speechModel.get().call(prompt);
            byte[] audioBytes = response.getResult().getOutput();

            return new LlmTtsResponse(providerId(), request.getModel(), audioBytes,
                    request.getResponseFormat() != null ? request.getResponseFormat() : "mp3");
        } catch (Exception ex) {
            throw mapException(providerId(), ex);
        }
    }

    /** Deployment moderation (text or multimodal parts): {@code POST {base-url}/moderations}, categories kept as the upstream names them. */
    private LlmModerationResponse moderateWire(LlmModerationRequest request) {
        if (probeBaseUrl == null && (globalBaseUrl == null || globalBaseUrl.isBlank())) {
            throw new UnsupportedOperationException("image moderation needs a base URL");
        }
        try {
            var json = new com.fasterxml.jackson.databind.ObjectMapper();
            java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("model", request.getModel());
            body.put("input", request.getInputParts() != null ? request.getInputParts() : request.getInput());
            String raw = probeBaseUrl != null ? probeBaseUrl : globalBaseUrl;
            String base = raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
            if (probeBaseUrl == null && !base.endsWith("/v1")) {
                base += "/v1"; // Spring AI's base URL carries no version segment
            }
            var http = java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/moderations"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + (probeBaseUrl != null ? probeKey : globalKey))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
            var resp = java.net.http.HttpClient.newHttpClient().send(http, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                throw new org.springframework.web.client.HttpClientErrorException(
                        org.springframework.http.HttpStatusCode.valueOf(resp.statusCode()), resp.body());
            }
            var root = json.readTree(resp.body());
            var first = root.path("results").path(0);
            java.util.Map<String, Boolean> categories = new java.util.LinkedHashMap<>();
            java.util.Map<String, Double> scores = new java.util.LinkedHashMap<>();
            for (var e : first.path("categories").properties()) {
                categories.put(e.getKey(), e.getValue().asBoolean());
            }
            for (var e : first.path("category_scores").properties()) {
                scores.put(e.getKey(), e.getValue().asDouble());
            }
            java.util.Map<String, java.util.List<String>> applied = null;
            if (first.path("category_applied_input_types").isObject()) {
                applied = new java.util.LinkedHashMap<>();
                for (var e : first.path("category_applied_input_types").properties()) {
                    java.util.List<String> types = new java.util.ArrayList<>();
                    e.getValue().forEach(t -> types.add(t.asText()));
                    applied.put(e.getKey(), types);
                }
            }
            return new LlmModerationResponse(providerId(), root.path("model").asText(request.getModel()),
                    first.path("flagged").asBoolean(), categories, scores, applied);
        } catch (Exception ex) {
            throw mapException(providerId(), ex);
        }
    }

    @Override
    public LlmModerationResponse moderate(LlmModerationRequest request) {
        if (request.getInputParts() != null || (moderationModel.isEmpty() && probeBaseUrl != null)) {
            return moderateWire(request);
        }
        if (moderationModel.isEmpty()) {
            throw new UnsupportedOperationException("OpenAI content moderation is not configured");
        }
        try {
            var prompt = new org.springframework.ai.moderation.ModerationPrompt(request.getInput());
            var response = moderationModel.get().call(prompt);

            boolean flagged = false;
            java.util.Map<String, Boolean> categories = new java.util.LinkedHashMap<>();
            java.util.Map<String, Double> scores = new java.util.LinkedHashMap<>();
            var modOutput = response.getResult().getOutput();
            if (modOutput != null && modOutput.getResults() != null && !modOutput.getResults().isEmpty()) {
                var firstHit = modOutput.getResults().get(0);
                if (firstHit != null) {
                    flagged = firstHit.isFlagged();
                    var c = firstHit.getCategories();
                    if (c != null) {
                        categories.put("sexual", c.isSexual());
                        categories.put("hate", c.isHate());
                        categories.put("harassment", c.isHarassment());
                        categories.put("self-harm", c.isSelfHarm());
                        categories.put("sexual/minors", c.isSexualMinors());
                        categories.put("hate/threatening", c.isHateThreatening());
                        categories.put("violence/graphic", c.isViolenceGraphic());
                        categories.put("self-harm/intent", c.isSelfHarmIntent());
                        categories.put("self-harm/instructions", c.isSelfHarmInstructions());
                        categories.put("harassment/threatening", c.isHarassmentThreatening());
                        categories.put("violence", c.isViolence());
                    }
                    var sc = firstHit.getCategoryScores();
                    if (sc != null) {
                        scores.put("sexual", sc.getSexual());
                        scores.put("hate", sc.getHate());
                        scores.put("harassment", sc.getHarassment());
                        scores.put("self-harm", sc.getSelfHarm());
                        scores.put("sexual/minors", sc.getSexualMinors());
                        scores.put("hate/threatening", sc.getHateThreatening());
                        scores.put("violence/graphic", sc.getViolenceGraphic());
                        scores.put("self-harm/intent", sc.getSelfHarmIntent());
                        scores.put("self-harm/instructions", sc.getSelfHarmInstructions());
                        scores.put("harassment/threatening", sc.getHarassmentThreatening());
                        scores.put("violence", sc.getViolence());
                    }
                }
            }

            return new LlmModerationResponse(providerId(), request.getModel(), flagged, categories, scores);
        } catch (Exception ex) {
            throw mapException(providerId(), ex);
        }
    }

    // ── Private Helpers ───────────────────────────────────────

    private Prompt buildPrompt(LlmChatRequest req) {
        List<Message> msgs = com.llmate.provider.OpenAiChatSupport.messages(req);
    OpenAiChatOptions.Builder opts = OpenAiChatOptions.builder().model(req.getModel());
        // ask for the usage chunk of a stream (only sent by Spring AI on streaming calls); cost and limits need it
        opts.streamUsage(!com.llmate.provider.StreamUsage.disabled(req));
    com.llmate.provider.OpenAiChatSupport.applyHeaders(opts, req);
    com.llmate.provider.OpenAiChatSupport.applyN(opts, req);
    com.llmate.provider.OpenAiChatSupport.applyPassthrough(opts, req);
        if (req.getTemperature() != null)
            opts.temperature((double) req.getTemperature());
        if (req.getMaxTokens() != null)
            opts.maxTokens(req.getMaxTokens());
        if (req.getTopP() != null)
          opts.topP(req.getTopP());
        if (req.getStop() != null && !req.getStop().isEmpty())
          opts.stop(req.getStop());
        if (req.getSeed() != null)
          opts.seed(req.getSeed());
        if (req.getUser() != null)
          opts.user(req.getUser());
        if (req.getReasoningEffort() != null)
          opts.reasoningEffort(req.getReasoningEffort());
        if ("json_object".equals(req.getResponseFormat()))
          opts.responseFormat(org.springframework.ai.openai.OpenAiChatModel.ResponseFormat.builder()
                  .type(org.springframework.ai.openai.OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT).build());
        else if ("json_schema".equals(req.getResponseFormat()) && req.getResponseSchema() != null)
          opts.responseFormat(org.springframework.ai.openai.OpenAiChatModel.ResponseFormat.builder()
                  .type(org.springframework.ai.openai.OpenAiChatModel.ResponseFormat.Type.JSON_SCHEMA)
                  .jsonSchema(req.getResponseSchema()).build());
        com.llmate.provider.OpenAiChatSupport.applyTools(opts, req);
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
                finishReason = spring.getResult().getMetadata().getFinishReason().toLowerCase(java.util.Locale.ROOT);
            }
        }
        LlmUsage usage = LlmUsage.empty();
        if (spring.getMetadata() != null && spring.getMetadata().getUsage() != null) {
            var u = spring.getMetadata().getUsage();
            int p = u.getPromptTokens() != null ? u.getPromptTokens().intValue() : 0;
            int c = u.getTotalTokens() != null ? u.getCompletionTokens().intValue() : 0;
            usage = com.llmate.provider.UsageDetails.apply(LlmUsage.of(p, c), u);
        }
        return new LlmChatResponse(UUID.randomUUID().toString(), providerId(), req.getModel(),
                spring.getResults().size() > 1 ? com.llmate.provider.OpenAiChatSupport.choices(spring)
                : List.of(new LlmChoice(0, assistantMessage(spring, content), finishReason)),
                usage, Instant.now());
    }

    private LlmException mapException(String provider, Throwable ex) {
        return ProviderErrorClassifier.classify(provider, ex);
    }

  private static LlmMessage assistantMessage(ChatResponse spring, String content) {
    LlmMessage m = LlmMessage.assistant(content);
    if (spring.getResult() != null) {
      m.setToolCalls(com.llmate.provider.OpenAiChatSupport.toolCalls(spring.getResult().getOutput()));
      m.setRefusal(com.llmate.provider.OpenAiChatSupport.refusal(spring.getResult().getOutput()));
    }
    return m;
  }
}
