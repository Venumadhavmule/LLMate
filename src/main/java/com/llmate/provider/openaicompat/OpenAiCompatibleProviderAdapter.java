package com.llmate.provider.openaicompat;

import com.llmate.provider.ProviderErrorClassifier;
import com.llmate.exception.LlmAuthException;
import com.llmate.exception.LlmProviderException;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.exception.LlmException;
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
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Abstract base class for LLM providers that expose an OpenAI-compatible REST
 * API.
 *
 * <p>
 * Many providers (Groq, DeepSeek, Perplexity, NVIDIA, etc.) implement the
 * OpenAI chat completions API contract. This base class reuses Spring AI's
 * {@link OpenAiChatModel} pointed at a custom base URL, eliminating the need
 * for a dedicated Spring AI starter for each provider.
 *
 * <p>
 * Subclasses only need to provide:
 * <ul>
 * <li>{@link #providerId()}</li>
 * <li>{@link #displayName()}</li>
 * <li>{@link #capabilities()}</li>
 * </ul>
 *
 * <p>
 * The constructor takes an API key and base URL, then creates a private
 * {@link OpenAiChatModel} instance configured for that endpoint.
 */
public abstract class OpenAiCompatibleProviderAdapter implements LlmProviderAdapter {

  private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleProviderAdapter.class);

  protected final OpenAiChatModel chatModel;
  protected final OpenAiEmbeddingModel embeddingModel;

  protected OpenAiCompatibleProviderAdapter(String apiKey, String baseUrl) {
    this(apiKey, baseUrl, null);
  }

  /** {@code httpTimeout} (nullable) is the hard timeout of the SDK client: the connection is closed when it expires. */
  protected OpenAiCompatibleProviderAdapter(String apiKey, String baseUrl, java.time.Duration httpTimeout) {
    this(apiKey, baseUrl, httpTimeout, null);
  }

  /** {@code customizer} (nullable) may set further client options (organization, Azure) before the model is built. */
  protected OpenAiCompatibleProviderAdapter(String apiKey, String baseUrl, java.time.Duration httpTimeout,
      java.util.function.Consumer<OpenAiChatOptions.Builder> customizer) {
    this(apiKey, baseUrl, httpTimeout, customizer, null);
  }

  /** {@code embeddingCustomizer} (nullable) sets the embedding client options (Azure deployment and version). */
  protected OpenAiCompatibleProviderAdapter(String apiKey, String baseUrl, java.time.Duration httpTimeout,
      java.util.function.Consumer<OpenAiChatOptions.Builder> customizer,
      java.util.function.Consumer<OpenAiEmbeddingOptions.Builder> embeddingCustomizer) {
    // The router owns retries: do not let the SDK retry underneath it.
    var opts = OpenAiChatOptions.builder()
        .baseUrl(baseUrl).apiKey(apiKey).maxRetries(0)
        .model("gpt-4o-mini").temperature(0.7);
    if (httpTimeout != null) {
      opts.timeout(httpTimeout);
    }
    if (customizer != null) {
      customizer.accept(opts);
    }
    this.chatModel = OpenAiChatModel.builder().options(opts.build()).build();
    var embOpts = OpenAiEmbeddingOptions.builder().baseUrl(baseUrl).apiKey(apiKey).maxRetries(0);
    if (httpTimeout != null) {
      embOpts.timeout(httpTimeout);
    }
    if (embeddingCustomizer != null) {
      embeddingCustomizer.accept(embOpts);
    }
    this.embeddingModel = OpenAiEmbeddingModel.builder().options(embOpts.build()).build();
    log.info("LLMate >> {} provider ready -> {}", displayName(), baseUrl);
  }

  @Override
  public LlmChatResponse chat(LlmChatRequest request) {
    log.debug("{} > chat model={} messages={}", providerId(), request.getModel(), request.getMessages().size());
    try {
      ChatResponse response = chatModel.call(buildPrompt(request));
      LlmChatResponse result = mapResponse(request, response);
      log.debug("{} [OK] chat tokens={}", providerId(), result.getUsage().getTotalTokens());
      return result;
    } catch (Exception ex) {
      throw mapException(ex);
    }
  }

  /** Embeddings on the same endpoint ({@code POST /embeddings}); only advertised when the subclass declares EMBEDDINGS. */
  @Override
  public LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
    log.debug("{} > embed model={} inputs={}", providerId(), request.getModel(), request.getInputs().size());
    try {
      OpenAiEmbeddingOptions options = OpenAiEmbeddingOptions.builder().model(request.getModel())
          .dimensions(request.getDimensions()).user(request.getUser()).build();
      var response = embeddingModel.call(new EmbeddingRequest(request.getInputs(), options));
      List<float[]> vectors = new ArrayList<>();
      response.getResults().forEach(r -> vectors.add(r.getOutput()));
      int promptTokens = 0;
      if (response.getMetadata() != null && response.getMetadata().getUsage() != null
          && response.getMetadata().getUsage().getPromptTokens() != null) {
        promptTokens = response.getMetadata().getUsage().getPromptTokens().intValue();
      }
      return new LlmEmbeddingResponse(providerId(), request.getModel(), vectors, LlmUsage.of(promptTokens, 0));
    } catch (Exception ex) {
      throw mapException(ex);
    }
  }

  @Override
  public Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
    log.debug("{} > stream model={}", providerId(), request.getModel());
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
              String fr = chunk.getResult().getMetadata().getFinishReason();
              done = "stop".equalsIgnoreCase(fr) || "tool_calls".equalsIgnoreCase(fr)
                      || "length".equalsIgnoreCase(fr) || "content_filter".equalsIgnoreCase(fr);
              if (done) {
                finish = fr.toLowerCase(java.util.Locale.ROOT);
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

  // -- Helpers --

  protected Prompt buildPrompt(LlmChatRequest req) {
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

  protected LlmChatResponse mapResponse(LlmChatRequest req, ChatResponse spring) {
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
      int c = u.getCompletionTokens() != null ? u.getCompletionTokens().intValue() : 0;
      usage = com.llmate.provider.UsageDetails.apply(LlmUsage.of(p, c), u);
    }
    return new LlmChatResponse(UUID.randomUUID().toString(), providerId(), req.getModel(),
        spring.getResults().size() > 1 ? com.llmate.provider.OpenAiChatSupport.choices(spring)
                : List.of(new LlmChoice(0, assistantMessage(spring, content), finishReason)),
        usage, Instant.now());
  }

  protected LlmException mapException(Throwable ex) {
    return ProviderErrorClassifier.classify(providerId(), ex);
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
