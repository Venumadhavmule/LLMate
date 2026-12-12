package com.llmate.provider;

import com.llmate.routing.Deployment;

/** Builds the adapter of one {@link Deployment} (own key / base URL) for a provider type. */
public interface ProviderClientFactory {

    /** The {@code provider} value of a {@code llmate.model-list} entry handled by this factory. */
    String providerType();

    /** The adapter's {@code providerId()} must be the deployment id. */
    LlmProviderAdapter create(Deployment deployment);

    /**
     * As {@link #create(Deployment)}, also given the deployment's {@code timeout} (null: none) to set as the hard timeout of
     * the HTTP client, so the connection is closed when the gateway gives up. Factories that cannot do it ignore it.
     */
    default LlmProviderAdapter create(Deployment deployment, java.time.Duration httpTimeout) {
        return create(deployment);
    }
}
