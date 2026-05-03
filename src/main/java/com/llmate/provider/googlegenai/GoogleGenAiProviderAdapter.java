package com.llmate.provider.googlegenai;

import com.llmate.model.LlmCapability;
import com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * LLMate provider adapter for Google GenAI (Gemini API) — OpenAI-compatible
 * mode.
 *
 * <p>
 * Models: gemini-2.0-flash, gemini-1.5-pro, gemini-1.5-flash
 *
 * <p>
 * Uses the Google AI Studio API with OpenAI-compatible endpoint.
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.googlegenai.enabled", havingValue = "true")
public class GoogleGenAiProviderAdapter extends OpenAiCompatibleProviderAdapter {

  public GoogleGenAiProviderAdapter(
      @Value("${llmate.providers.googlegenai.api-key:}") String apiKey,
      @Value("${llmate.providers.googlegenai.base-url:https://generativelanguage.googleapis.com/v1beta/openai}") String baseUrl) {
    super(apiKey, baseUrl);
  }

  @Override
  public String providerId() {
    return "googlegenai";
  }

  @Override
  public String displayName() {
    return "Google GenAI";
  }

  @Override
  public Set<LlmCapability> capabilities() {
    return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING, LlmCapability.VISION, LlmCapability.JSON_MODE);
  }
}
