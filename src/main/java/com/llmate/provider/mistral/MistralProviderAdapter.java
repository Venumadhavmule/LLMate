package com.llmate.provider.mistral;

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
import org.springframework.ai.mistralai.MistralAiChatModel;
import org.springframework.ai.mistralai.MistralAiChatOptions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * LLMate provider adapter for Mistral AI.
 *
 * <p>
 * Supported models: mistral-large-latest, mistral-medium-latest,
 * mistral-small-latest, open-mistral-7b, open-mixtral-8x7b, codestral-latest
 *
 * <p>
 * Required config:
 * 
 * <pre>
 * llmate.providers.mistral.enabled=true
 * spring.ai.mistralai.api-key=...
 * </pre>
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.mistral.enabled", havingValue = "true")
public class MistralProviderAdapter implements LlmProviderAdapter {

  private static final Logger log = LoggerFactory.getLogger(MistralProviderAdapter.class);

  private final MistralAiChatModel chatModel;

  private final String id;

  private final String probeBaseUrl;

  private final String probeKey;

  /** Model of the deployment, used by moderation when the request carries none. */
  private String deploymentModel;

  /** One deployment of a model group: own key / base URL (chat and streaming only). */
  public MistralProviderAdapter(com.llmate.routing.Deployment d) {
    this(d, null);
  }

  /** {@code httpTimeout} (nullable) is the hard timeout of the blocking and the streaming HTTP clients. */
  public MistralProviderAdapter(com.llmate.routing.Deployment d, java.time.Duration httpTimeout) {
    this.id = d.id();
    this.probeBaseUrl = d.baseUrl();
    this.probeKey = d.apiKey();
    this.deploymentModel = d.model();
    var ab = org.springframework.ai.mistralai.api.MistralAiApi.builder().baseUrl(d.baseUrl()).apiKey(d.apiKey());
    if (httpTimeout != null) {
      ab.restClientBuilder(com.llmate.provider.HttpTimeouts.restClient(httpTimeout))
          .webClientBuilder(com.llmate.provider.HttpTimeouts.webClient(httpTimeout));
    }
    org.springframework.ai.mistralai.api.MistralAiApi api = ab.build();
    this.chatModel = MistralAiChatModel.builder().mistralAiApi(api)
        // The router owns retries: no retry underneath it.
        .retryTemplate(new org.springframework.core.retry.RetryTemplate(org.springframework.core.retry.RetryPolicy.withMaxRetries(0)))
        .options(MistralAiChatOptions.builder().model(d.model()).build())
        .build();
    log.info("LLMate >> Mistral AI deployment {} ready -> {}", id, d.baseUrl());
  }

  /** Health probe of a deployment: {@code GET {base-url}/models}. */
  @Override
  public boolean isAvailable() {
    return com.llmate.provider.ModelsProbe.isUp(probeBaseUrl, probeKey, java.time.Duration.ofSeconds(5));
  }

  /** Factory for provider type {@code mistral}. */
  @Component
  public static class Factory implements com.llmate.provider.ProviderClientFactory {
    @Override
    public String providerType() {
      return "mistral";
    }

    @Override
    public LlmProviderAdapter create(com.llmate.routing.Deployment deployment) {
      return new MistralProviderAdapter(deployment);
    }

    @Override
    public LlmProviderAdapter create(com.llmate.routing.Deployment deployment, java.time.Duration httpTimeout) {
      return new MistralProviderAdapter(deployment, httpTimeout);
    }
  }

  @org.springframework.beans.factory.annotation.Autowired
  public MistralProviderAdapter(
      MistralAiChatModel chatModel) {
    this.id = "mistral";
    this.probeBaseUrl = null; // the global adapter is not probed
    this.probeKey = null;
    this.chatModel = chatModel;
    log.info("LLMate >> Mistral AI provider ready");
  }

  @Override
  public String providerId() {
    return id;
  }

  @Override
  public String displayName() {
    return "Mistral AI";
  }

  @Override
  public Set<LlmCapability> capabilities() {
    return Set.of(
        LlmCapability.CHAT,
        LlmCapability.STREAMING,
        LlmCapability.TOOL_CALLING,
        LlmCapability.JSON_MODE,
        LlmCapability.MODERATION);
  }

  @Override
  public LlmChatResponse chat(LlmChatRequest request) {
    log.debug("Mistral > chat model={} messages={}", request.getModel(), request.getMessages().size());
    try {
      ChatResponse response = chatModel.call(buildPrompt(request));
      LlmChatResponse result = mapResponse(request, response);
      log.debug("Mistral [OK] chat tokens={}", result.getUsage().getTotalTokens());
      return result;
    } catch (Exception ex) {
      throw mapException(ex);
    }
  }

  @Override
  public Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
    log.debug("Mistral > stream model={}", request.getModel());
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
        .onErrorMap(this::mapException);
  }

  private Prompt buildPrompt(LlmChatRequest req) {
    List<Message> msgs = com.llmate.provider.OpenAiChatSupport.messages(req);
    MistralAiChatOptions.Builder opts = MistralAiChatOptions.builder()
        .model(req.getModel());
    if (req.getTemperature() != null)
      opts.temperature(req.getTemperature());
    if (req.getMaxTokens() != null)
      opts.maxTokens(req.getMaxTokens());
    if (req.getTopP() != null)
      opts.topP(req.getTopP());
    if (req.getStop() != null && !req.getStop().isEmpty())
      opts.stop(req.getStop());
    if (req.getSeed() != null)
      opts.randomSeed(req.getSeed());
    var callbacks = com.llmate.provider.OpenAiChatSupport.callbacks(req);
    opts.toolCallbacks(callbacks);
    String choice = callbacks.isEmpty() ? null : com.llmate.provider.OpenAiChatSupport.toolChoiceKind(req.getToolChoice());
    if (choice != null) {
      // Mistral knows auto / any / none: "required" and a named function both mean "some tool"
      opts.toolChoice(choice.equals("auto") ? org.springframework.ai.mistralai.api.MistralAiApi.ChatCompletionRequest.ToolChoice.AUTO
          : choice.equals("none") ? org.springframework.ai.mistralai.api.MistralAiApi.ChatCompletionRequest.ToolChoice.NONE
          : org.springframework.ai.mistralai.api.MistralAiApi.ChatCompletionRequest.ToolChoice.ANY);
    }
    return new Prompt(msgs, opts.build());
  }

  private LlmChatResponse mapResponse(LlmChatRequest req, ChatResponse spring) {
    String content = "", finishReason = "stop";
    if (spring.getResult() != null && spring.getResult().getOutput() != null) {
      content = spring.getResult().getOutput().getText();
      if (content == null)
        content = "";
      if (spring.getResult().getMetadata() != null && spring.getResult().getMetadata().getFinishReason() != null)
        finishReason = spring.getResult().getMetadata().getFinishReason();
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

  /** Mistral moderation: {@code POST {base-url}/v1/moderations} ({@code {model, input}} -> {@code results[].categories/category_scores}). Deployments only. */
  @Override
  public LlmModerationResponse moderate(LlmModerationRequest request) {
    if (probeBaseUrl == null) {
      throw new UnsupportedOperationException("Mistral content moderation needs a model-list deployment");
    }
    if (request.getInputParts() != null) {
      throw new UnsupportedOperationException("Mistral moderation does not take image input");
    }
    try {
      var json = new com.fasterxml.jackson.databind.ObjectMapper();
      String model = request.getModel() != null ? request.getModel() : deploymentModel;
      String base = probeBaseUrl.endsWith("/") ? probeBaseUrl.substring(0, probeBaseUrl.length() - 1) : probeBaseUrl;
      var http = java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/v1/moderations"))
          .header("Content-Type", "application/json").header("Authorization", "Bearer " + probeKey)
          .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
              json.writeValueAsString(java.util.Map.of("model", model, "input", java.util.List.of(request.getInput())))))
          .build();
      var resp = java.net.http.HttpClient.newHttpClient().send(http, java.net.http.HttpResponse.BodyHandlers.ofString());
      if (resp.statusCode() >= 400) {
        throw new org.springframework.web.client.HttpClientErrorException(
            org.springframework.http.HttpStatusCode.valueOf(resp.statusCode()), resp.body());
      }
      var first = json.readTree(resp.body()).path("results").path(0);
      java.util.Map<String, Boolean> categories = new java.util.LinkedHashMap<>();
      java.util.Map<String, Double> scores = new java.util.LinkedHashMap<>();
      boolean flagged = false;
      for (var e : first.path("categories").properties()) {
        categories.put(e.getKey(), e.getValue().asBoolean());
        flagged |= e.getValue().asBoolean();
      }
      for (var e : first.path("category_scores").properties()) {
        scores.put(e.getKey(), e.getValue().asDouble());
      }
      return new LlmModerationResponse(providerId(), model, flagged, categories, scores);
    } catch (Exception ex) {
      throw mapException(ex);
    }
  }

  private LlmException mapException(Throwable ex) {
    return ProviderErrorClassifier.classify(providerId(), ex);
  }
}
