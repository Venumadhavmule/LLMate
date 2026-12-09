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
    this(d, httpTimeout, false);
  }

  GenericOpenAiCompatibleAdapter(Deployment d, java.time.Duration httpTimeout, boolean azure) {
    super(d.apiKey(), d.baseUrl(), httpTimeout, customizer(d, azure));
    this.id = d.id();
    this.baseUrl = d.baseUrl();
    this.apiKey = d.apiKey();
  }

  /** Organization header, and for {@code azure-openai} the Azure endpoint style with its service version. */
  static java.util.function.Consumer<org.springframework.ai.openai.OpenAiChatOptions.Builder> customizer(Deployment d, boolean azure) {
    return opts -> {
      String org = d.options().get(Deployment.ORGANIZATION);
      if (org != null) {
        opts.organizationId(org);
      }
      if (azure) {
        opts.azure(true).deploymentName(d.model());
        String v = d.options().get(Deployment.API_VERSION);
        if (v != null) {
          opts.azureOpenAIServiceVersion(com.openai.azure.AzureOpenAIServiceVersion.fromString(v));
        }
      }
    };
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

  /** Factory for provider type {@code azure-openai}: the OpenAI chat API of an Azure resource ({@code api-version}, deployment name = model). */
  @Component
  public static class AzureFactory implements ProviderClientFactory {
    @Override
    public String providerType() {
      return "azure-openai";
    }

    @Override
    public LlmProviderAdapter create(Deployment deployment) {
      return new GenericOpenAiCompatibleAdapter(deployment, null, true);
    }

    @Override
    public LlmProviderAdapter create(Deployment deployment, java.time.Duration httpTimeout) {
      return new GenericOpenAiCompatibleAdapter(deployment, httpTimeout, true);
    }
  }
}
