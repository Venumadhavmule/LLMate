package com.llmate.routing;

import com.llmate.model.LlmUsage;

/**
 * Cost of one call from its token usage and a per-million-token price (LiteLLM {@code completion_cost}). Pure; an
 * unpriced call has no cost ({@code null}, never 0).
 *
 * <p>A price is {@code {input, output}} or {@code {input, output, cacheRead, cacheWrite}}; a missing or NaN cache
 * price bills the cached tokens at the input price. Cached tokens are part of the prompt tokens.
 */
public final class CostCalculator {

    private CostCalculator() {
    }

    /** Cost of the plain input, output, cache reads and cache writes of a call, plus a fixed per-call margin. */
    public record Cost(double input, double output, double cacheRead, double cacheWrite, double fixed) {
        public Cost(double input, double output) {
            this(input, output, 0, 0, 0);
        }

        public Cost(double input, double output, double cacheRead, double cacheWrite) {
            this(input, output, cacheRead, cacheWrite, 0);
        }

        /** Every token component times {@code factor}; the fixed amount is not a percentage and stays as it is. */
        public Cost scaled(double factor) {
            return new Cost(input * factor, output * factor, cacheRead * factor, cacheWrite * factor, fixed);
        }

        /** The same cost with a fixed amount added per call (LiteLLM {@code cost_margin_config.fixed_amount}). */
        public Cost plus(double amount) {
            return new Cost(input, output, cacheRead, cacheWrite, fixed + amount);
        }

        public double total() {
            return input + output + cacheRead + cacheWrite + fixed;
        }
    }

    /**
     * @param price {input, output[, cacheRead, cacheWrite]} per million tokens, or null when unpriced
     * @return the cost, or null when {@code price} or {@code usage} is missing
     */
    public static Cost of(double[] price, LlmUsage usage) {
        if (price == null || price.length < 2 || usage == null) {
            return null;
        }
        if (price.length >= 9 && usage.getPromptTokens() > price[4]) {
            // LiteLLM: above the threshold the whole call is billed at the higher tier; missing entries keep the base price
            double[] t = price.clone();
            for (int k = 0; k < 4; k++) {
                if (!Double.isNaN(price[5 + k])) {
                    t[k] = price[5 + k];
                }
            }
            price = java.util.Arrays.copyOf(t, 4);
        }
        int read = Math.max(0, usage.getCachedTokens());
        int write = Math.max(0, usage.getCacheCreationTokens());
        int plain = Math.max(0, usage.getPromptTokens() - read - write);
        double readPrice = price.length > 2 && !Double.isNaN(price[2]) ? price[2] : price[0];
        double writePrice = price.length > 3 && !Double.isNaN(price[3]) ? price[3] : price[0];
        return new Cost(plain * price[0] / 1_000_000d, usage.getCompletionTokens() * price[1] / 1_000_000d,
                read * readPrice / 1_000_000d, write * writePrice / 1_000_000d);
    }

    /** Factor for a discount (fraction off) then a margin (fraction on top): {@code (1 - discount) * (1 + margin)}. */
    public static double factor(double discount, double margin) {
        return (1 - discount) * (1 + margin);
    }

    /**
     * Price range of a model group (LiteLLM {@code model_group_pricing}): min / max input and output price per million
     * tokens over the priced deployments, and how many are priced; null when none is.
     */
    public static java.util.Map<String, Object> groupPricing(java.util.List<double[]> prices, int deployments) {
        var priced = prices.stream().filter(p -> p != null && p.length >= 2).toList();
        if (priced.isEmpty()) {
            return null;
        }
        var m = new java.util.LinkedHashMap<String, Object>();
        m.put("inputCostPerMillion", java.util.Map.of("min", priced.stream().mapToDouble(p -> p[0]).min().getAsDouble(),
                "max", priced.stream().mapToDouble(p -> p[0]).max().getAsDouble()));
        m.put("outputCostPerMillion", java.util.Map.of("min", priced.stream().mapToDouble(p -> p[1]).min().getAsDouble(),
                "max", priced.stream().mapToDouble(p -> p[1]).max().getAsDouble()));
        m.put("pricedDeployments", priced.size());
        m.put("deployments", deployments);
        return m;
    }
}
