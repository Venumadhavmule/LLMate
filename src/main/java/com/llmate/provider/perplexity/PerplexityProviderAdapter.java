package com.llmate.provider.perplexity;

import com.llmate.model.LlmCapability;
import com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * LLMate provider adapter for Perplexity AI — search-augmented LLMs.
 *
 * <p>
 * Models: sonar-pro, sonar, sonar-reasoning
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.perplexity.enabled", havingValue = "true")
public class PerplexityProviderAdapter extends OpenAiCompatibleProviderAdapter {

  public PerplexityProviderAdapter(
      @Value("${llmate.providers.perplexity.api-key:}") String apiKey,
      @Value("${llmate.providers.perplexity.base-url:https://api.perplexity.ai}") String baseUrl) {
    super(apiKey, baseUrl);
  }

  @Override
  public String providerId() {
    return "perplexity";
  }

  @Override
  public String displayName() {
    return "Perplexity AI";
  }

  @Override
  public Set<LlmCapability> capabilities() {
    return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING);
  }
}
