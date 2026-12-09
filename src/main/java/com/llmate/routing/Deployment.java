package com.llmate.routing;

/**
 * One concrete upstream behind a public model group (LiteLLM {@code model_list} entry): a group name, a provider
 * type, the upstream model, its own key and base URL. Several deployments may share one group.
 * The API key is never printed.
 */
public record Deployment(String id, String group, String providerType, String model, String apiKey,
                         String baseUrl, double weight, int order,
                         int maxParallelRequests, int rpm, int tpm, java.time.Duration cooldownTime,
                         java.util.Set<String> tags) {

    public Deployment {
        tags = tags == null ? java.util.Set.of() : java.util.Set.copyOf(tags);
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
