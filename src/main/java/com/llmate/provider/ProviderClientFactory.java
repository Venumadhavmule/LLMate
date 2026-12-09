package com.llmate.provider;

import com.llmate.routing.Deployment;

/** Builds the adapter of one {@link Deployment} (own key / base URL) for a provider type. */
public interface ProviderClientFactory {

    /** The {@code provider} value of a {@code llmate.model-list} entry handled by this factory. */
    String providerType();

    /** The adapter's {@code providerId()} must be the deployment id. */
    LlmProviderAdapter create(Deployment deployment);
}
