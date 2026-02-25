package com.llmate.provider.zhipuai;

import com.llmate.model.LlmCapability;
import com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * LLMate provider adapter for ZhiPu AI (GLM) — OpenAI-compatible API.
 *
 * <p>
 * Models: glm-4-plus, glm-4, glm-4-flash, glm-3-turbo
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.zhipuai.enabled", havingValue = "true")
public class ZhiPuAiProviderAdapter extends OpenAiCompatibleProviderAdapter {

  public ZhiPuAiProviderAdapter(
      @Value("${llmate.providers.zhipuai.api-key:}") String apiKey,
      @Value("${llmate.providers.zhipuai.base-url:https://open.bigmodel.cn/api/paas/v4}") String baseUrl) {
    super(apiKey, baseUrl);
  }

  @Override
  public String providerId() {
    return "zhipuai";
  }

  @Override
  public String displayName() {
    return "ZhiPu AI";
  }

  @Override
  public Set<LlmCapability> capabilities() {
    return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING, LlmCapability.TOOL_CALLING, LlmCapability.VISION);
  }
}
