package com.llmate.routing;

import com.llmate.exception.LlmFailureKind;

import java.util.List;

/**
 * Structured summary of one routing decision (requested name, lookup keys, primary, attempts, served target,
 * fallback depth, retries, final failure). Built by the gateway for chat, streaming and non-chat calls; today it
 * only feeds the DEBUG log line, but it is the object to expose later (LiteLLM {@code StandardLoggingRoutingDecision}).
 *
 * @param operation chat, or the capability name of a non-chat call
 * @param served    {@code provider/model} that answered, or null when the call failed
 * @param error     final failure kind, or null on success
 */
public record RoutingDecision(
        String operation,
        String requested,
        List<String> keys,
        String primary,
        List<String> attempted,
        String served,
        int fallbackDepth,
        int retries,
        LlmFailureKind error,
        Double cost,
        List<java.util.Map<String, String>> candidates,
        String complexityTier
) {
    /** With candidates, no complexity tier. */
    public RoutingDecision(String operation, String requested, List<String> keys, String primary, List<String> attempted,
                           String served, int fallbackDepth, int retries, LlmFailureKind error, Double cost,
                           List<java.util.Map<String, String>> candidates) {
        this(operation, requested, keys, primary, attempted, served, fallbackDepth, retries, error, cost, candidates, null);
    }

    /** With cost, no candidates. */
    public RoutingDecision(String operation, String requested, List<String> keys, String primary, List<String> attempted,
                           String served, int fallbackDepth, int retries, LlmFailureKind error, Double cost) {
        this(operation, requested, keys, primary, attempted, served, fallbackDepth, retries, error, cost, null, null);
    }

    /** Without cost (unpriced or not known). */
    public RoutingDecision(String operation, String requested, List<String> keys, String primary, List<String> attempted,
                           String served, int fallbackDepth, int retries, LlmFailureKind error) {
        this(operation, requested, keys, primary, attempted, served, fallbackDepth, retries, error, null, null, null);
    }


    public RoutingDecision {
        keys = keys == null ? List.of() : List.copyOf(keys);
        attempted = attempted == null ? List.of() : List.copyOf(attempted);
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
    }

    /** One-line form used by the DEBUG log. */
    public String toLogLine() {
        return "LLMate decision: op=" + operation + " requested='" + requested + "' keys=" + keys
                + " primary=" + primary + " attempted=" + attempted + " served=" + served
                + " fallbackDepth=" + fallbackDepth + " retries=" + retries + " error=" + error + (cost == null ? "" : " cost=" + cost) + (complexityTier == null ? "" : " tier=" + complexityTier)
                + (candidates.isEmpty() ? "" : " candidates=" + candidates);
    }
}
