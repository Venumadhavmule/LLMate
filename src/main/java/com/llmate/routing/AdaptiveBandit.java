package com.llmate.routing;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;

/**
 * Thompson-sampling core of the adaptive router (LiteLLM {@code router_strategy/adaptive_router/bandit.py} and
 * {@code config.py}). Each (request type, model) cell is a Beta(alpha, beta) posterior; per request every eligible model
 * is sampled once and the best {@code qualityWeight * sample + costWeight * normalizedCost} wins. Pure functions, no I/O;
 * the random source is injected.
 */
public final class AdaptiveBandit {

    /** LiteLLM {@code RequestType} (fixed v0 taxonomy). */
    public enum RequestType {
        CODE_GENERATION, CODE_UNDERSTANDING, TECHNICAL_DESIGN, ANALYTICAL_REASONING, WRITING, FACTUAL_LOOKUP, GENERAL
    }

    public static final double DEFAULT_QUALITY_WEIGHT = 0.7;
    public static final double DEFAULT_COST_WEIGHT = 0.3;
    /** Cold-start prior mean per quality tier (1..3). */
    private static final double[] BASE_TIER_WEIGHT = {0.3, 0.5, 0.7};
    public static final double STRENGTH_BONUS = 0.3;
    /** Prior mass alpha + beta: about 10 real observations move it noticeably. */
    public static final double COLD_START_MASS = 10.0;
    /** Hard cap on alpha + beta; an update that would exceed it is dropped (no rescaling). */
    public static final double SAMPLE_CAP = 200;

    private AdaptiveBandit() {
    }

    /** Posterior of one cell. */
    public record Cell(double alpha, double beta) {
        public double mean() {
            double t = alpha + beta;
            return t > 0 ? alpha / t : 0.5;
        }

        /** Real observations seen (the prior mass is not data). */
        public int totalSamples() {
            return Math.max(0, (int) (alpha + beta - COLD_START_MASS));
        }
    }

    /** Cold-start prior: mean = tier base (+ bonus when the type is a declared strength), capped at 0.95, mass 10. */
    public static Cell initialCell(int qualityTier, Collection<RequestType> strengths, RequestType type) {
        if (qualityTier < 1 || qualityTier > BASE_TIER_WEIGHT.length) {
            throw new IllegalArgumentException("quality_tier=" + qualityTier + " is not supported; valid tiers are [1, 2, 3]");
        }
        double mean = Math.min(0.95, BASE_TIER_WEIGHT[qualityTier - 1]
                + (strengths != null && strengths.contains(type) ? STRENGTH_BONUS : 0.0));
        return new Cell(mean * COLD_START_MASS, (1.0 - mean) * COLD_START_MASS);
    }

    /** A learning update; dropped (the same cell is returned) when it would push alpha + beta over {@link #SAMPLE_CAP}. */
    public static Cell applyDelta(Cell cell, double deltaAlpha, double deltaBeta) {
        double a = cell.alpha() + deltaAlpha;
        double b = cell.beta() + deltaBeta;
        return a + b > SAMPLE_CAP ? cell : new Cell(a, b);
    }

    /** One draw from Beta(alpha, beta), in [0, 1]. */
    public static double thompsonSample(Cell cell, RandomGenerator rng) {
        double x = gamma(cell.alpha(), rng);
        double y = gamma(cell.beta(), rng);
        double s = x + y;
        return s > 0 ? x / s : 0.5;
    }

    /** Gamma(shape, 1) by Marsaglia-Tsang (shape below 1 boosted by U^(1/shape)). */
    private static double gamma(double shape, RandomGenerator rng) {
        if (shape < 1.0) {
            return gamma(shape + 1.0, rng) * Math.pow(rng.nextDouble(), 1.0 / shape);
        }
        double d = shape - 1.0 / 3.0;
        double c = 1.0 / Math.sqrt(9.0 * d);
        while (true) {
            double x = rng.nextGaussian();
            double v = 1.0 + c * x;
            if (v <= 0) {
                continue;
            }
            v = v * v * v;
            double u = rng.nextDouble();
            if (u < 1.0 - 0.0331 * x * x * x * x || Math.log(u) < 0.5 * x * x + d * (1.0 - v + Math.log(v))) {
                return d * v;
            }
        }
    }

    /** Raw cost mapped to [0, 1], 0 = most expensive, 1 = cheapest; 0.5 without spread. */
    public static double normalizedCost(double modelCost, Collection<Double> allCosts) {
        if (allCosts == null || allCosts.isEmpty()) {
            return 0.5;
        }
        double lo = Double.POSITIVE_INFINITY;
        double hi = Double.NEGATIVE_INFINITY;
        for (double c : allCosts) {
            lo = Math.min(lo, c);
            hi = Math.max(hi, c);
        }
        return hi == lo ? 0.5 : 1.0 - (modelCost - lo) / (hi - lo);
    }

    public static double score(double qualitySample, double modelCost, Collection<Double> allCosts, double qualityWeight, double costWeight) {
        return qualityWeight * qualitySample + costWeight * normalizedCost(modelCost, allCosts);
    }

    /** Samples every cell once and returns the model with the highest score (first one on a tie, in map order). */
    public static String pickBest(Map<String, Cell> cells, Map<String, Double> modelCosts, double qualityWeight, double costWeight,
                                  RandomGenerator rng) {
        if (cells == null || cells.isEmpty()) {
            throw new IllegalArgumentException("pickBest called with no models");
        }
        List<Double> all = List.copyOf(modelCosts.values());
        String best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Map.Entry<String, Cell> e : cells.entrySet()) {
            double s = score(thompsonSample(e.getValue(), rng), modelCosts.get(e.getKey()), all, qualityWeight, costWeight);
            if (s > bestScore) {
                bestScore = s;
                best = e.getKey();
            }
        }
        return best;
    }
}
