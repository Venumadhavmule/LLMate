package com.llmate.provider.openaicompat;

import com.llmate.model.LlmCapability;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderClientFactory;
import com.llmate.routing.Deployment;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * Chat / streaming adapter for one {@code llmate.model-list} deployment speaking the OpenAI chat API
 * (OpenAI itself, Azure OpenAI v1 endpoints, vLLM, LiteLLM proxy, any compatible server).
 * Its provider id is the deployment id, so every deployment is addressable, attempted and cooled on its own.
 */
public class GenericOpenAiCompatibleAdapter extends OpenAiCompatibleProviderAdapter {

  private final String id;
  private final String baseUrl;
  private final String apiKey;

  public GenericOpenAiCompatibleAdapter(Deployment d) {
    this(d, null);
  }

  public GenericOpenAiCompatibleAdapter(Deployment d, java.time.Duration httpTimeout) {
    super(d.apiKey(), d.baseUrl(), httpTimeout);
    this.id = d.id();
    this.baseUrl = d.baseUrl();
    this.apiKey = d.apiKey();
  }

  /** Health probe: {@code GET {base-url}/models} (see {@link com.llmate.provider.ModelsProbe}). */
  @Override
  public boolean isAvailable() {
    return com.llmate.provider.ModelsProbe.isUp(baseUrl, apiKey, java.time.Duration.ofSeconds(5));
  }

  @Override
  public String providerId() {
    return id;
  }

  @Override
  public String displayName() {
    return "OpenAI-compatible deployment " + id;
  }

  @Override
  public Set<LlmCapability> capabilities() {
    return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING);
  }

  /** Factory for provider type {@code openai-compatible}. */
  @Component
  public static class Factory implements ProviderClientFactory {
    @Override
    public String providerType() {
      return "openai-compatible";
    }

    @Override
    public LlmProviderAdapter create(Deployment deployment) {
      return new GenericOpenAiCompatibleAdapter(deployment);
    }

    @Override
    public LlmProviderAdapter create(Deployment deployment, java.time.Duration httpTimeout) {
      return new GenericOpenAiCompatibleAdapter(deployment, httpTimeout);
    }
  }
}
