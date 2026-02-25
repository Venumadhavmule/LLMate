package com.llmate.provider.qianfan;

import com.llmate.model.LlmCapability;
import com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * LLMate provider adapter for Baidu QianFan (ERNIE) — OpenAI-compatible API.
 *
 * <p>
 * Models: ernie-4.0-8k, ernie-3.5-8k, ernie-speed-8k
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.qianfan.enabled", havingValue = "true")
public class QianFanProviderAdapter extends OpenAiCompatibleProviderAdapter {

  public QianFanProviderAdapter(
      @Value("${llmate.providers.qianfan.api-key:}") String apiKey,
      @Value("${llmate.providers.qianfan.base-url:https://qianfan.baidubce.com/v2}") String baseUrl) {
    super(apiKey, baseUrl);
  }

  @Override
  public String providerId() {
    return "qianfan";
  }

  @Override
  public String displayName() {
    return "QianFan (ERNIE)";
  }

  @Override
  public Set<LlmCapability> capabilities() {
    return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING);
  }
}
