package com.llmate.provider.groq;

import com.llmate.model.LlmCapability;
import com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * LLMate provider adapter for Groq — ultra-fast LLM inference.
 *
 * <p>
 * Groq uses an OpenAI-compatible API. No extra Maven dependency needed.
 *
 * <p>
 * Models: llama-3.3-70b-versatile, llama-3.1-8b-instant, mixtral-8x7b-32768,
 * gemma2-9b-it, deepseek-r1-distill-llama-70b
 *
 * <p>
 * Config:
 * 
 * <pre>
 * llmate.providers.groq.enabled=true
 * llmate.providers.groq.api-key=gsk_...
 * </pre>
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.groq.enabled", havingValue = "true")
public class GroqProviderAdapter extends OpenAiCompatibleProviderAdapter {

  public GroqProviderAdapter(
      @Value("${llmate.providers.groq.api-key:}") String apiKey,
      @Value("${llmate.providers.groq.base-url:https://api.groq.com/openai/v1}") String baseUrl) {
    super(apiKey, baseUrl);
  }

  @Override
  public String providerId() {
    return "groq";
  }

  @Override
  public String displayName() {
    return "Groq";
  }

  @Override
  public Set<LlmCapability> capabilities() {
    return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING, LlmCapability.TOOL_CALLING, LlmCapability.JSON_MODE);
  }
}
