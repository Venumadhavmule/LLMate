package com.llmate.routing;

import java.util.List;

/**
 * Narrows the deployments a pick may choose from (LiteLLM router plugin / pre-call filter). Runs after the built-in
 * filters (tags, cooldown, soft limits), in bean order. Returning an empty list is an error
 * ({@code LlmNoProviderFoundException}): unlike the built-in filters there is no safety net back to the unfiltered pool.
 */
@FunctionalInterface
public interface CandidateFilter {
    List<Deployment> filter(String group, List<Deployment> candidates);
}
