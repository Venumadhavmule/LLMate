package com.llmate.routing;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Quality-tier router (LiteLLM {@code router_strategy/quality_router/quality_router.py}). Every candidate model declares a
 * quality tier, optional keywords and an optional order. A keyword found in the user message (case-insensitive substring)
 * short-circuits to its model; else the complexity tier is mapped to a quality tier and the first model at that tier
 * (or the nearest higher, then the nearest lower tier) is taken. Pure: classification of the prompt is done by the caller.
 */
public final class QualityRouter {

    /** One candidate: {@code cost} is the input price (null: unpriced, loses price ties), {@code order} null sorts last. */
    public record Candidate(String model, int tier, List<String> keywords, Integer order, Double cost) { }

    /** A keyword match: the model and the keyword that matched. */
    public record KeywordMatch(String model, String keyword) { }

    private final String name;
    private final String defaultModel;
    private final Map<String, Integer> complexityToQuality;
    private final List<Candidate> candidates;
    /** Tier to its models, each tier sorted by (order, cost, name). */
    private final TreeMap<Integer, List<String>> byTier = new TreeMap<>();

    public QualityRouter(String name, String defaultModel, Map<String, Integer> complexityToQuality, List<Candidate> candidates) {
        this.name = name;
        this.defaultModel = defaultModel == null || defaultModel.isBlank() ? null : defaultModel.trim();
        this.complexityToQuality = complexityToQuality;
        this.candidates = List.copyOf(candidates);
        for (Candidate c : this.candidates) {
            byTier.computeIfAbsent(c.tier(), t -> new ArrayList<>()).add(c.model());
        }
        Comparator<String> within = Comparator.comparingDouble((String m) -> orderOf(find(m)))
                .thenComparingDouble(m -> costOf(find(m))).thenComparing(m -> m);
        byTier.values().forEach(l -> l.sort(within));
    }

    public String name() {
        return name;
    }

    public String defaultModel() {
        return defaultModel;
    }

    private Candidate find(String model) {
        return candidates.stream().filter(c -> c.model().equals(model)).findFirst().orElseThrow();
    }

    private static double orderOf(Candidate c) {
        return c.order() == null ? Double.POSITIVE_INFINITY : c.order();
    }

    private static double costOf(Candidate c) {
        return c.cost() == null ? Double.POSITIVE_INFINITY : c.cost();
    }

    /** The model whose keyword is in {@code userMessage}: highest tier, then order, then cheapest, then name. */
    public Optional<KeywordMatch> keywordOverride(String userMessage) {
        String text = userMessage.toLowerCase(Locale.ROOT);
        List<KeywordMatch> hits = new ArrayList<>();
        for (Candidate c : candidates) {
            for (String kw : c.keywords()) {
                if (kw != null && !kw.isEmpty() && text.contains(kw.toLowerCase(Locale.ROOT))) {
                    hits.add(new KeywordMatch(c.model(), kw.toLowerCase(Locale.ROOT)));
                    break;
                }
            }
        }
        return hits.stream().min(Comparator.<KeywordMatch>comparingInt(h -> -find(h.model()).tier())
                .thenComparingDouble(h -> orderOf(find(h.model()))).thenComparingDouble(h -> costOf(find(h.model())))
                .thenComparing(KeywordMatch::model));
    }

    /** The quality tier a complexity tier maps to; null when the table has no entry for it. */
    public Integer qualityOf(ComplexityRouter.Tier complexity) {
        return complexityToQuality.get(complexity.name().toLowerCase(Locale.ROOT));
    }

    /** Exact tier, else the next higher tier with a model, else the nearest lower, else the default model, else null. */
    public String modelForTier(int tier) {
        List<String> exact = byTier.get(tier);
        if (exact != null && !exact.isEmpty()) {
            return exact.get(0);
        }
        var higher = byTier.higherEntry(tier);
        if (higher != null) {
            return higher.getValue().get(0);
        }
        var lower = byTier.lowerEntry(tier);
        if (lower != null) {
            return lower.getValue().get(0);
        }
        return defaultModel;
    }
}
