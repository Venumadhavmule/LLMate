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

  /** One deployment of a model group: own key / base URL (chat and streaming only). */
  public MistralProviderAdapter(com.llmate.routing.Deployment d) {
    this.id = d.id();
    org.springframework.ai.mistralai.api.MistralAiApi api = org.springframework.ai.mistralai.api.MistralAiApi
        .builder().baseUrl(d.baseUrl()).apiKey(d.apiKey()).build();
    this.chatModel = MistralAiChatModel.builder().mistralAiApi(api)
        .options(MistralAiChatOptions.builder().model(d.model()).build())
        .build();
    log.info("LLMate >> Mistral AI deployment {} ready -> {}", id, d.baseUrl());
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
  }

  @org.springframework.beans.factory.annotation.Autowired
  public MistralProviderAdapter(
      MistralAiChatModel chatModel) {
    this.id = "mistral";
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
                  .provider(providerId())
                  .model(request.getModel())
                  .deltaContent(delta)
                  .finished(done)
                  .usage(com.llmate.provider.StreamUsage.of(chunk))
                  .build();
        })
        .onErrorMap(this::mapException);
  }

  private Prompt buildPrompt(LlmChatRequest req) {
    List<Message> msgs = new ArrayList<>();
    for (LlmMessage m : req.getMessages()) {
      msgs.add(switch (m.getRole()) {
        case SYSTEM -> new SystemMessage(m.getContent());
        case ASSISTANT -> new AssistantMessage(m.getContent());
        default -> new UserMessage(m.getContent());
      });
    }
    MistralAiChatOptions.Builder opts = MistralAiChatOptions.builder()
        .model(req.getModel());
    if (req.getTemperature() != null)
      opts.temperature(req.getTemperature());
    if (req.getMaxTokens() != null)
      opts.maxTokens(req.getMaxTokens());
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
      usage = LlmUsage.of(p, c);
    }
    return new LlmChatResponse(UUID.randomUUID().toString(), providerId(), req.getModel(),
        List.of(new LlmChoice(0, LlmMessage.assistant(content), finishReason)),
        usage, Instant.now());
  }

  @Override
  public LlmModerationResponse moderate(LlmModerationRequest request) {
    throw new UnsupportedOperationException(
        "Mistral content moderation is not configured or available in this Spring AI version");
  }

  private LlmException mapException(Throwable ex) {
    return ProviderErrorClassifier.classify(providerId(), ex);
  }
}
