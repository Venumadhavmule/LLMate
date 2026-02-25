package com.llmate.provider.moonshot;

import com.llmate.model.LlmCapability;
import com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * LLMate provider adapter for Moonshot AI (Kimi) — OpenAI-compatible API.
 *
 * <p>
 * Models: moonshot-v1-8k, moonshot-v1-32k, moonshot-v1-128k
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.moonshot.enabled", havingValue = "true")
public class MoonshotProviderAdapter extends OpenAiCompatibleProviderAdapter {

  public MoonshotProviderAdapter(
      @Value("${llmate.providers.moonshot.api-key:}") String apiKey,
      @Value("${llmate.providers.moonshot.base-url:https://api.moonshot.cn/v1}") String baseUrl) {
    super(apiKey, baseUrl);
  }

  @Override
  public String providerId() {
    return "moonshot";
  }

  @Override
  public String displayName() {
    return "Moonshot AI";
  }

  @Override
  public Set<LlmCapability> capabilities() {
    return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING);
  }
}
