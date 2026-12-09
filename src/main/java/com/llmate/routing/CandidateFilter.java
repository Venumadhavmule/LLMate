package com.llmate.routing;

import java.util.List;

/**
 * Narrows the deployments a pick may choose from (LiteLLM router plugin / pre-call filter). Runs after the built-in
 * filters (tags, cooldown, soft limits), in bean order. Returning an empty list is an error
 * ({@code LlmNoDeploymentException}, 503): unlike the built-in filters there is no safety net back to the unfiltered pool.
 *
 * <p>The abstract method is the group-only form, so lambdas keep working. A filter that needs the call (request size,
 * tags, batch) overrides {@link #filter(PickContext, List)} instead; the default of that method calls the group-only one.
 */
@FunctionalInterface
public interface CandidateFilter {

    List<Deployment> filter(String group, List<Deployment> candidates);

    /** Name used in the error when this filter leaves nothing; lambdas and anonymous classes get a generic name. */
    default String name() {
        String n = getClass().getSimpleName();
        return n.isEmpty() || n.contains("$$") ? "custom filter" : n;
    }

    /** The request-aware form; the default ignores the context and calls {@link #filter(String, List)}. */
    default List<Deployment> filter(PickContext ctx, List<Deployment> candidates) {
        return filter(ctx.group(), candidates);
    }
}
