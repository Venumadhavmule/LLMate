package com.llmate.provider.nvidia;

import com.llmate.model.LlmCapability;
import com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * LLMate provider adapter for NVIDIA NIM — OpenAI-compatible inference.
 *
 * <p>
 * Models: meta/llama-3.1-405b-instruct, nvidia/nemotron-4-340b-instruct,
 * mistralai/mixtral-8x22b-instruct-v0.1
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.nvidia.enabled", havingValue = "true")
public class NvidiaProviderAdapter extends OpenAiCompatibleProviderAdapter {

  public NvidiaProviderAdapter(
      @Value("${llmate.providers.nvidia.api-key:}") String apiKey,
      @Value("${llmate.providers.nvidia.base-url:https://integrate.api.nvidia.com/v1}") String baseUrl) {
    super(apiKey, baseUrl);
  }

  @Override
  public String providerId() {
    return "nvidia";
  }

  @Override
  public String displayName() {
    return "NVIDIA NIM";
  }

  @Override
  public Set<LlmCapability> capabilities() {
    return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING, LlmCapability.TOOL_CALLING);
  }
}
