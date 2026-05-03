package com.llmate.provider.ocigenai;

import com.llmate.model.LlmCapability;
import com.llmate.provider.openaicompat.OpenAiCompatibleProviderAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * LLMate provider adapter for OCI Generative AI — OpenAI-compatible API.
 *
 * <p>
 * Models: cohere.command-r-plus, meta.llama-3.1-405b-instruct
 */
@Component
@ConditionalOnProperty(name = "llmate.providers.ocigenai.enabled", havingValue = "true")
public class OciGenAiProviderAdapter extends OpenAiCompatibleProviderAdapter {

  public OciGenAiProviderAdapter(
      @Value("${llmate.providers.ocigenai.api-key:}") String apiKey,
      @Value("${llmate.providers.ocigenai.base-url:https://inference.generativeai.us-chicago-1.oci.oraclecloud.com/20231130/actions/chat}") String baseUrl) {
    super(apiKey, baseUrl);
  }

  @Override
  public String providerId() {
    return "ocigenai";
  }

  @Override
  public String displayName() {
    return "OCI GenAI";
  }

  @Override
  public Set<LlmCapability> capabilities() {
    return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING);
  }
}
