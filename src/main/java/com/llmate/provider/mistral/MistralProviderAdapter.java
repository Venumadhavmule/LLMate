package com.llmate.provider.mistral;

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

  public MistralProviderAdapter(
      MistralAiChatModel chatModel) {
    this.chatModel = chatModel;
    log.info("LLMate >> Mistral AI provider ready");
  }

  @Override
  public String providerId() {
    return "mistral";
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
    log.debug("Mistral > chat model={} messages={}", request.model(), request.messages().size());
    try {
      ChatResponse response = chatModel.call(buildPrompt(request));
      LlmChatResponse result = mapResponse(request, response);
      log.debug("Mistral [OK] chat tokens={}", result.usage().totalTokens());
      return result;
    } catch (Exception ex) {
      throw mapException(ex);
    }
  }

  @Override
  public Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
    log.debug("Mistral > stream model={}", request.model());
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
          return new LlmStreamChunk(streamId, "mistral", request.model(), delta, done, null);
        })
        .onErrorMap(this::mapException);
  }

  private Prompt buildPrompt(LlmChatRequest req) {
    List<Message> msgs = new ArrayList<>();
    for (LlmMessage m : req.messages()) {
      msgs.add(switch (m.role()) {
        case SYSTEM -> new SystemMessage(m.content());
        case ASSISTANT -> new AssistantMessage(m.content());
        default -> new UserMessage(m.content());
      });
    }
    MistralAiChatOptions.Builder opts = MistralAiChatOptions.builder().model(req.model());
    if (req.temperature() != null)
      opts.temperature((double) req.temperature());
    if (req.maxTokens() != null)
      opts.maxTokens(req.maxTokens());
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
    return new LlmChatResponse(UUID.randomUUID().toString(), "mistral", req.model(),
        List.of(new LlmChoice(0, LlmMessage.assistant(content), finishReason)),
        usage, Instant.now());
  }

  @Override
  public LlmModerationResponse moderate(LlmModerationRequest request) {
    throw new UnsupportedOperationException(
        "Mistral content moderation is not configured or available in this Spring AI version");
  }

  private LlmProviderException mapException(Throwable ex) {
    String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
    if (msg.contains("401") || msg.contains("Unauthorized"))
      return new LlmAuthException("mistral");
    if (msg.contains("429") || msg.contains("rate_limit"))
      return new LlmRateLimitException("mistral", msg);
    return new LlmProviderException("mistral", msg, ex);
  }
}
