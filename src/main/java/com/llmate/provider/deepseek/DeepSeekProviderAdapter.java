package com.llmate.provider.deepseek;

import com.llmate.model.LlmCapability;
import com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * LLMate provider adapter for DeepSeek — OpenAI-compatible API.
 *
 * <p>
 * Models: deepseek-chat, deepseek-coder, deepseek-reasoner
 *
 * <p>
 * Config:
 * 
 * <pre>
 * llmate.providers.deepseek.enabled=true
 * llmate.providers.deepseek.api-key=sk-...
 * </pre>
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.deepseek.enabled", havingValue = "true")
public class DeepSeekProviderAdapter extends OpenAiCompatibleProviderAdapter {

  public DeepSeekProviderAdapter(
      @Value("${llmate.providers.deepseek.api-key:}") String apiKey,
      @Value("${llmate.providers.deepseek.base-url:https://api.deepseek.com}") String baseUrl) {
    super(apiKey, baseUrl);
  }

  @Override
  public String providerId() {
    return "deepseek";
  }

  @Override
  public String displayName() {
    return "DeepSeek";
  }

  @Override
  public Set<LlmCapability> capabilities() {
    return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING, LlmCapability.JSON_MODE);
  }
}
