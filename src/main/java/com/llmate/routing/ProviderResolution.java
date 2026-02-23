package com.llmate.routing;

import com.llmate.provider.LlmProviderAdapter;

/**
 * The result of routing a request — holds the resolved adapter, provider ID, and model name.
 * Produced by {@link LlmRouter} and consumed by {@link com.llmate.gateway.LlmGateway}.
 */
public record ProviderResolution(
        LlmProviderAdapter adapter,
        String resolvedProvider,
        String resolvedModel
) {
    /** Short description for logging: "openai/gpt-4o-mini" */
    public String describe() {
        return resolvedProvider + "/" + resolvedModel;
    }
}
