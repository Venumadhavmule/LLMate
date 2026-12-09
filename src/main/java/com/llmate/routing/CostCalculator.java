package com.llmate.routing;

import com.llmate.model.LlmUsage;

/**
 * Cost of one call from its token usage and a per-million-token price (LiteLLM {@code completion_cost} for the
 * plain input / output case). Pure; an unpriced call has no cost ({@code null}, never 0).
 */
public final class CostCalculator {

    private CostCalculator() {
    }

    /** Input and output cost of a call, and their sum. */
    public record Cost(double input, double output) {
        public double total() {
            return input + output;
        }
    }

    /**
     * @param price {input, output} per million tokens, or null when unpriced
     * @return the cost, or null when {@code price} or {@code usage} is missing
     */
    public static Cost of(double[] price, LlmUsage usage) {
        if (price == null || price.length < 2 || usage == null) {
            return null;
        }
        return new Cost(usage.getPromptTokens() * price[0] / 1_000_000d,
                usage.getCompletionTokens() * price[1] / 1_000_000d);
    }
}
