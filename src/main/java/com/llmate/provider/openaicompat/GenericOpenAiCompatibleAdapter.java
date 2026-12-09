package com.llmate.provider.openaicompat;

import com.llmate.model.LlmCapability;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderClientFactory;
import com.llmate.routing.Deployment;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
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
  /** Azure only: images are served on {@code /openai/deployments/{model}/images/generations}. */
  private final org.springframework.ai.openai.OpenAiImageModel imageModel;
  private final String deploymentModel;
  /** Entra ID token source of an {@code azure-openai} deployment that authenticates with Entra; else null. */
  private final AzureEntraTokenSource entra;

  public GenericOpenAiCompatibleAdapter(Deployment d) {
    this(d, null);
  }

  public GenericOpenAiCompatibleAdapter(Deployment d, java.time.Duration httpTimeout) {
    this(d, httpTimeout, false);
  }

  GenericOpenAiCompatibleAdapter(Deployment d, java.time.Duration httpTimeout, boolean azure) {
    super(d.apiKey(), d.baseUrl(), httpTimeout, customizer(d, azure), embeddingCustomizer(d, azure));
    this.id = d.id();
    this.baseUrl = d.baseUrl();
    this.apiKey = d.apiKey();
    this.imageModel = azure ? azureImageModel(d, httpTimeout) : null;
    this.deploymentModel = d.model();
    this.entra = azure && AzureEntraTokenSource.isEntra(d) ? AzureEntraTokenSource.forDeployment(d) : null;
  }

  private static org.springframework.ai.openai.OpenAiImageModel azureImageModel(Deployment d, java.time.Duration httpTimeout) {
    var opts = org.springframework.ai.openai.OpenAiImageOptions.builder().baseUrl(d.baseUrl()).apiKey(d.apiKey())
        .maxRetries(0).azure(true).deploymentName(d.model());
    bearer(d, true, opts::credential);
    if (httpTimeout != null) {
      opts.timeout(httpTimeout);
    }
    String v = d.options().get(Deployment.API_VERSION);
    if (v != null) {
      opts.azureOpenAIServiceVersion(com.openai.azure.AzureOpenAIServiceVersion.fromString(v));
    }
    return org.springframework.ai.openai.OpenAiImageModel.builder().options(opts.build()).build();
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
        bearer(d, azure, opts::credential);
      }
    };
  }

  /** Entra ID deployments send {@code Authorization: Bearer <token>} in place of the {@code api-key}. */
  static void bearer(Deployment d, boolean azure, java.util.function.Consumer<com.openai.credential.Credential> sink) {
    if (azure && AzureEntraTokenSource.isEntra(d)) {
      sink.accept(com.openai.credential.BearerTokenCredential.create(AzureEntraTokenSource.forDeployment(d)));
    }
  }

  /** Azure embeddings go to {@code /openai/deployments/{model}/embeddings} with the same {@code api-version}. */
  static java.util.function.Consumer<OpenAiEmbeddingOptions.Builder> embeddingCustomizer(Deployment d, boolean azure) {
    return opts -> {
      if (azure) {
        opts.azure(true).deploymentName(d.model());
        String v = d.options().get(Deployment.API_VERSION);
        if (v != null) {
          opts.azureOpenAIServiceVersion(com.openai.azure.AzureOpenAIServiceVersion.fromString(v));
        }
        bearer(d, azure, opts::credential);
      }
    };
  }

  /** Health probe: {@code GET {base-url}/models} (see {@link com.llmate.provider.ModelsProbe}). */
  @Override
  public boolean isAvailable() {
    if (entra != null) {
      try {
        return com.llmate.provider.ModelsProbe.isUp(baseUrl, entra.get(), java.time.Duration.ofSeconds(5));
      } catch (RuntimeException e) {
        return false; // no token, no deployment
      }
    }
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
    return imageModel == null
        ? Set.of(LlmCapability.CHAT, LlmCapability.STREAMING, LlmCapability.EMBEDDINGS)
        : Set.of(LlmCapability.CHAT, LlmCapability.STREAMING, LlmCapability.EMBEDDINGS, LlmCapability.IMAGE_GENERATION);
  }

  /** Azure image generation (the deployment name is the model); other compatible servers do not advertise it. */
  @Override
  public com.llmate.model.LlmImageResponse generateImage(com.llmate.model.LlmImageRequest request) {
    if (imageModel == null) {
      return super.generateImage(request);
    }
    try {
      var options = org.springframework.ai.openai.OpenAiImageOptions.builder()
          .model(request.getModel() != null ? request.getModel() : deploymentModel)
          .n(request.getN() != null ? request.getN() : 1)
          .width(1024).height(1024).build();
      var response = imageModel.call(new org.springframework.ai.image.ImagePrompt(request.getPrompt(), options));
      java.util.List<com.llmate.model.LlmImageResponse.GeneratedImage> images = response.getResults().stream()
          .map(gen -> new com.llmate.model.LlmImageResponse.GeneratedImage(gen.getOutput().getUrl(),
              gen.getOutput().getB64Json(), null))
          .toList();
      return new com.llmate.model.LlmImageResponse(id, request.getModel(), images, java.time.Instant.now());
    } catch (Exception ex) {
      throw mapException(ex);
    }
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
