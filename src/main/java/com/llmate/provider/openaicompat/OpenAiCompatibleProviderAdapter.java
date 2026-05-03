package com.llmate.provider.openaicompat;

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
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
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

  protected OpenAiCompatibleProviderAdapter(String apiKey, String baseUrl) {
    OpenAiApi api = new OpenAiApi(baseUrl, apiKey);
    this.chatModel = new OpenAiChatModel(api);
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

  @Override
  public Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
    log.debug("{} > stream model={}", providerId(), request.getModel());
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
          return LlmStreamChunk.builder()
                  .id(streamId)
                  .provider(providerId())
                  .model(request.getModel())
                  .deltaContent(delta)
                  .finished(done)
                  .build();
        })
        .onErrorMap(this::mapException);
  }

  // -- Helpers --

  protected Prompt buildPrompt(LlmChatRequest req) {
    List<Message> msgs = new ArrayList<>();
    for (LlmMessage m : req.getMessages()) {
      msgs.add(switch (m.getRole()) {
        case SYSTEM -> new SystemMessage(m.getContent());
        case ASSISTANT -> new AssistantMessage(m.getContent());
        default -> new UserMessage(m.getContent());
      });
    }
    OpenAiChatOptions.Builder opts = OpenAiChatOptions.builder().model(req.getModel());
    if (req.getTemperature() != null)
      opts.temperature((double) req.getTemperature());
    if (req.getMaxTokens() != null)
      opts.maxTokens(req.getMaxTokens());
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
    return new LlmChatResponse(UUID.randomUUID().toString(), providerId(), req.getModel(),
        List.of(new LlmChoice(0, LlmMessage.assistant(content), finishReason)),
        usage, Instant.now());
  }

  protected LlmException mapException(Throwable ex) {
    String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();

    // Check if the cause chain contains an HTTP response exception
    Throwable cause = ex;
    while (cause != null) {
      if (cause instanceof org.springframework.web.client.HttpStatusCodeException httpEx) {
        int status = httpEx.getStatusCode().value();
        String body = httpEx.getResponseBodyAsString();

        if (status == 401 || status == 403) {
          return new LlmAuthException("[" + providerId() + "] Authentication failed (HTTP " + status + "): " + body,
              ex);
        }
        if (status == 429) {
          return new LlmRateLimitException("[" + providerId() + "] Rate limit exceeded (HTTP 429): " + body, ex);
        }
        return new LlmProviderException(providerId(), "HTTP " + status + ": " + body, ex);
      }
      cause = cause.getCause();
    }

    // Fallback string matching if the exception type isn't a known HTTP wrapper
    if (msg.contains("401") || msg.contains("403") || msg.toLowerCase().contains("unauthorized")
        || msg.contains("invalid_api_key")) {
      return new LlmAuthException("[" + providerId() + "] Authentication failed: " + msg, ex);
    }
    if (msg.contains("429") || msg.toLowerCase().contains("rate_limit") || msg.toLowerCase().contains("quota")
        || msg.toLowerCase().contains("too many requests")) {
      return new LlmRateLimitException("[" + providerId() + "] Rate limit exceeded: " + msg, ex);
    }
    return new LlmProviderException(providerId(), msg, ex);
  }
}
