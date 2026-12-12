package com.llmate.routing;

import com.llmate.provider.LlmProviderAdapter;

/**
 * The result of routing a request — holds the resolved adapter, provider ID, and model name.
 * Produced by {@link LlmRouter} and consumed by {@link com.llmate.gateway.LlmGateway}.
 * For a deployment of a model group, {@code resolvedProvider} is the deployment id and {@code group} the group name.
 */
public record ProviderResolution(
        LlmProviderAdapter adapter,
        String resolvedProvider,
        String resolvedModel,
        String group
) {
    public ProviderResolution(LlmProviderAdapter adapter, String resolvedProvider, String resolvedModel) {
        this(adapter, resolvedProvider, resolvedModel, null);
    }

    /** Short description for logging: "openai/gpt-4o-mini" */
    public String describe() {
        return resolvedProvider + "/" + resolvedModel;
    }
}
