package com.llmate.provider.huggingface;

import com.llmate.model.LlmCapability;
import com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * LLMate provider adapter for Hugging Face Inference Endpoints —
 * OpenAI-compatible.
 *
 * <p>
 * Supports any model deployed on HF Inference Endpoints with the
 * OpenAI-compatible chat completions format (TGI, vLLM, TEI).
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.huggingface.enabled", havingValue = "true")
public class HuggingFaceProviderAdapter extends OpenAiCompatibleProviderAdapter {

  public HuggingFaceProviderAdapter(
      @Value("${llmate.providers.huggingface.api-key:}") String apiKey,
      @Value("${llmate.providers.huggingface.base-url:https://api-inference.huggingface.co/v1}") String baseUrl) {
    super(apiKey, baseUrl);
  }

  @Override
  public String providerId() {
    return "huggingface";
  }

  @Override
  public String displayName() {
    return "Hugging Face";
  }

  @Override
  public Set<LlmCapability> capabilities() {
    return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING);
  }
}
