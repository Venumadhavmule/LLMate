package com.llmate.provider.cohere;

import com.llmate.model.LlmCapability;
import com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * LLMate provider adapter for Cohere — OpenAI-compatible API.
 *
 * <p>
 * Models: command-r-plus, command-r, command-light
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.cohere.enabled", havingValue = "true")
public class CohereProviderAdapter extends OpenAiCompatibleProviderAdapter {

  public CohereProviderAdapter(
      @Value("${llmate.providers.cohere.api-key:}") String apiKey,
      @Value("${llmate.providers.cohere.base-url:https://api.cohere.com/compatibility/v1}") String baseUrl) {
    super(apiKey, baseUrl);
  }

  @Override
  public String providerId() {
    return "cohere";
  }

  @Override
  public String displayName() {
    return "Cohere";
  }

  @Override
  public Set<LlmCapability> capabilities() {
    return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING, LlmCapability.TOOL_CALLING);
  }
}
