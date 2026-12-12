package com.llmate.routing;

import java.util.Locale;

/** How a model group picks one deployment (LiteLLM {@code routing_strategy}). Pure and table-testable. */
public enum SelectionStrategy {
    /** Weighted random (LiteLLM {@code simple-shuffle}). */
    SIMPLE_SHUFFLE,
    /** Fewest in-flight requests, weighted random among ties (LiteLLM {@code least-busy}). */
    LEAST_BUSY,
    /** Lowest moving-average latency; deployments without a sample are tried first (LiteLLM {@code latency-based-routing}). */
    LOWEST_LATENCY,
    /** Fewest tokens used in the last minute, then fewest requests (LiteLLM {@code usage-based-routing}). */
    LOWEST_USAGE,
    /** Cheapest configured {@code cost-per-million-tokens}; deployments without a price come last (LiteLLM {@code cost-based-routing}). */
    LOWEST_COST,
    /** A {@link DeploymentSelector} bean, named in {@code custom:<beanName>}. */
    CUSTOM;

    /** The bean name of a {@code custom:<name>} strategy, or null. */
    public static String customName(String s) {
        return s != null && s.trim().toLowerCase(Locale.ROOT).startsWith("custom:") && s.trim().length() > 7
                ? s.trim().substring(7).trim() : null;
    }

    public static SelectionStrategy parse(String s) {
        if (s == null || s.isBlank()) {
            return SIMPLE_SHUFFLE;
        }
        if (customName(s) != null) {
            return CUSTOM;
        }
        return switch (s.trim().toLowerCase(Locale.ROOT)) {
            case "simple-shuffle", "shuffle", "provider-budget-routing" -> SIMPLE_SHUFFLE;
            case "least-busy" -> LEAST_BUSY;
            case "latency-based-routing", "lowest-latency" -> LOWEST_LATENCY;
            case "usage-based-routing", "usage-based-routing-v2", "lowest-usage" -> LOWEST_USAGE;
            case "cost-based-routing", "lowest-cost" -> LOWEST_COST;
            default -> throw new IllegalStateException("llmate.routing.strategy: unknown '" + s
                    + "', supported: simple-shuffle, least-busy, latency-based-routing, usage-based-routing");
        };
    }
}
