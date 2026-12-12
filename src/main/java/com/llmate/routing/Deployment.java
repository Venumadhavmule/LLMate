package com.llmate.routing;

/**
 * One concrete upstream behind a public model group (LiteLLM {@code model_list} entry): a group name, a provider
 * type, the upstream model, its own key and base URL. Several deployments may share one group.
 * The API key is never printed.
 */
public record Deployment(String id, String group, String providerType, String model, String apiKey,
                         String baseUrl, double weight, int order,
                         int maxParallelRequests, int rpm, int tpm, java.time.Duration cooldownTime,
                         java.util.Set<String> tags, java.util.Map<String, String> options) {

    /** Option keys of {@link #options()}. */
    public static final String API_VERSION = "api-version";
    public static final String ORGANIZATION = "organization";
    /** Azure Entra ID: a static bearer token, sent instead of the {@code api-key}. */
    public static final String AZURE_AD_TOKEN = "azure-ad-token";
    /** Azure Entra ID client-credentials grant ({@code azure-ad.*} of a model-list entry). */
    public static final String AZURE_AD_TENANT_ID = "azure-ad.tenant-id";
    public static final String AZURE_AD_CLIENT_ID = "azure-ad.client-id";
    public static final String AZURE_AD_CLIENT_SECRET = "azure-ad.client-secret";
    public static final String AZURE_AD_LOGIN_URL = "azure-ad.login-url";

    public Deployment {
        tags = tags == null ? java.util.Set.of() : java.util.Set.copyOf(tags);
        options = options == null ? java.util.Map.of() : java.util.Map.copyOf(options);
    }

    /** Without provider options. */
    public Deployment(String id, String group, String providerType, String model, String apiKey,
                      String baseUrl, double weight, int order, int maxParallelRequests, int rpm, int tpm,
                      java.time.Duration cooldownTime, java.util.Set<String> tags) {
        this(id, group, providerType, model, apiKey, baseUrl, weight, order, maxParallelRequests, rpm, tpm, cooldownTime, tags, null);
    }

    public Deployment(String id, String group, String providerType, String model, String apiKey,
                      String baseUrl, double weight, int order, int maxParallelRequests, int rpm, int tpm,
                      java.time.Duration cooldownTime) {
        this(id, group, providerType, model, apiKey, baseUrl, weight, order, maxParallelRequests, rpm, tpm, cooldownTime, null);
    }

    public Deployment(String id, String group, String providerType, String model, String apiKey,
                      String baseUrl, double weight, int order, int maxParallelRequests, int rpm, int tpm) {
        this(id, group, providerType, model, apiKey, baseUrl, weight, order, maxParallelRequests, rpm, tpm, null);
    }

    /** Without an {@code order}: the default tier 1. */
    public Deployment(String id, String group, String providerType, String model, String apiKey,
                      String baseUrl, double weight) {
        this(id, group, providerType, model, apiKey, baseUrl, weight, 1, 0, 0, 0, null);
    }

    /** Builder with the defaults of the short constructor (weight 1, order 1, no limits, no tags). */
    public static Builder builder(String id, String group, String providerType, String model) {
        return new Builder(id, group, providerType, model);
    }

    /** A builder holding this deployment's values. */
    public Builder toBuilder() {
        return new Builder(id, group, providerType, model).apiKey(apiKey).baseUrl(baseUrl).weight(weight).order(order)
                .maxParallelRequests(maxParallelRequests).rpm(rpm).tpm(tpm).cooldownTime(cooldownTime).tags(tags).options(options);
    }

    public static final class Builder {
        private final String id, group, providerType, model;
        private String apiKey, baseUrl;
        private double weight = 1;
        private int order = 1, maxParallelRequests, rpm, tpm;
        private java.time.Duration cooldownTime;
        private java.util.Set<String> tags;
        private java.util.Map<String, String> options;

        private Builder(String id, String group, String providerType, String model) {
            this.id = id;
            this.group = group;
            this.providerType = providerType;
            this.model = model;
        }

        public Builder apiKey(String v) { apiKey = v; return this; }
        public Builder baseUrl(String v) { baseUrl = v; return this; }
        public Builder weight(double v) { weight = v; return this; }
        public Builder order(int v) { order = v; return this; }
        public Builder maxParallelRequests(int v) { maxParallelRequests = v; return this; }
        public Builder rpm(int v) { rpm = v; return this; }
        public Builder tpm(int v) { tpm = v; return this; }
        public Builder cooldownTime(java.time.Duration v) { cooldownTime = v; return this; }
        public Builder tags(java.util.Set<String> v) { tags = v; return this; }
        public Builder options(java.util.Map<String, String> v) { options = v; return this; }

        public Deployment build() {
            return new Deployment(id, group, providerType, model, apiKey, baseUrl, weight, order,
                    maxParallelRequests, rpm, tpm, cooldownTime, tags, options);
        }
    }

    /** The implicit wildcard deployment of a provider (id = provider id, group {@code provider/*}, any model). */
    public static Deployment wildcard(String providerId) {
        return new Deployment(providerId, providerId + "/*", providerId, "*", null, null, 1);
    }

    public boolean isWildcard() {
        return "*".equals(model);
    }

    @Override
    public String toString() {
        return "Deployment[id=" + id + ", group=" + group + ", type=" + providerType + ", model=" + model
                + ", baseUrl=" + baseUrl + ", weight=" + weight + ", order=" + order
                + (maxParallelRequests > 0 ? ", maxParallel=" + maxParallelRequests : "")
                + (rpm > 0 ? ", rpm=" + rpm : "") + (tpm > 0 ? ", tpm=" + tpm : "") + (cooldownTime != null ? ", cooldown=" + cooldownTime : "")
                + (tags.isEmpty() ? "" : ", tags=" + new java.util.TreeSet<>(tags)) + "]";
    }
}
