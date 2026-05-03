package com.llmate.provider.minimax;

import com.llmate.model.LlmCapability;
import com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * LLMate provider adapter for MiniMax — OpenAI-compatible API.
 *
 * <p>
 * Models: abab6.5-chat, abab5.5-chat
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.minimax.enabled", havingValue = "true")
public class MiniMaxProviderAdapter extends OpenAiCompatibleProviderAdapter {

  public MiniMaxProviderAdapter(
      @Value("${llmate.providers.minimax.api-key:}") String apiKey,
      @Value("${llmate.providers.minimax.base-url:https://api.minimax.chat/v1}") String baseUrl) {
    super(apiKey, baseUrl);
  }

  @Override
  public String providerId() {
    return "minimax";
  }

  @Override
  public String displayName() {
    return "MiniMax";
  }

  @Override
  public Set<LlmCapability> capabilities() {
    return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING);
  }
}
