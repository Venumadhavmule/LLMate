package com.llmate.gateway;

import com.llmate.config.LlmateProperties;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmChatResponse;
import com.llmate.model.LlmUsage;
import com.llmate.model.LlmTranscriptionResponse;
import com.llmate.routing.CostCalculator;
import com.llmate.routing.Deployment;
import com.llmate.routing.LlmRouter;
import com.llmate.routing.ProviderResolution;
import com.llmate.routing.RoutingMetrics;
import java.util.List;
import java.util.Optional;

/**
 * Prices and budgets of the gateway (parity refactor 18.2 a): the cost of a call from the catalogue or deployment
 * price, the configured discount / margin / fixed amount per provider, the spend recorded into the budget windows,
 * and the refusal of a request whose budget is used up. No behaviour change: moved from {@link LlmGateway}.
 */
final class CostService {

    private final LlmRouter router;
    private final LlmateProperties props;
    private final RoutingMetrics metrics;

    CostService(LlmRouter router, LlmateProperties props, RoutingMetrics metrics) {
        this.router = router;
        this.props = props;
        this.metrics = metrics;
    }

    /** Input / output cost of {@code usage} at the price of the target behind a served-by value; null when unpriced. */
    CostCalculator.Cost costOfServed(String servedBy, com.llmate.model.LlmUsage usage) {
        if (servedBy == null || usage == null) {
            return null;
        }
        int slash = servedBy.indexOf('/');
        if (slash < 0) {
            return null;
        }
        var r = new ProviderResolution(null, servedBy.substring(0, slash), servedBy.substring(slash + 1));
        return adjusted(r.resolvedProvider(), computed(router.deployments().price(r).orElse(null), usage));
    }

    /** The provider-reported cost when the response carried one, else the price-table cost (LiteLLM: response cost first). */
    static CostCalculator.Cost computed(double[] price, com.llmate.model.LlmUsage usage) {
        if (usage != null && usage.getReportedCost() != null) {
            return new CostCalculator.Cost(usage.getReportedCost(), 0);
        }
        return CostCalculator.of(price, usage);
    }

    /** Cost of {@code n} generated images at the per-image price of the target behind {@code servedBy}; null when unpriced. */
    Double imageCostOfServed(String servedBy, int n, String size, String quality) {
        return unitCost(servedBy, n, i -> i.imagePrice(size, quality), 1d);
    }

    Double imageCostOfServed(String servedBy, int n) {
        return unitCost(servedBy, n, com.llmate.routing.ModelCatalog.Info::imageCost, 1d);
    }

    /** Cost of {@code chars} characters of speech input (per-million-character price); null when unpriced. */
    Double characterCostOfServed(String servedBy, int chars) {
        return unitCost(servedBy, chars, com.llmate.routing.ModelCatalog.Info::charCost, 1_000_000d);
    }

    /** Cost of {@code seconds} of transcribed audio at the per-second price of the target behind {@code servedBy}; null when unpriced. */
    Double secondCostOfServed(String servedBy, double seconds) {
        return unitCost(servedBy, 1, i -> i.secondCost() == null ? null : i.secondCost() * seconds, 1d);
    }

    /**
     * Cost of a token-priced transcription (LiteLLM {@code generic_cost_per_token}): audio input tokens at the audio
     * price, text input tokens at the input price, output tokens at the output price. Null when the model declares
     * no token price (a per-second model such as whisper).
     */
    Double tokenTranscriptionCostOfServed(String servedBy, com.llmate.model.LlmTranscriptionResponse.TokenUsage u) {
        int slash = servedBy == null ? -1 : servedBy.indexOf('/');
        if (slash < 0 || u == null) {
            return null;
        }
        var r = new ProviderResolution(null, servedBy.substring(0, slash), servedBy.substring(slash + 1));
        var info = infoOf(r).orElse(null);
        if (info == null || (info.audioInCost() == null && info.inCost() == null && info.outCost() == null)) {
            return null;
        }
        double audio = info.audioInCost() != null ? info.audioInCost() : info.inCost() != null ? info.inCost() : 0;
        double text = info.inCost() != null ? info.inCost() : 0;
        double out = info.outCost() != null ? info.outCost() : 0;
        double usd = (u.audioTokens() * audio + u.textTokens() * text + u.outputTokens() * out) / 1_000_000d;
        return usd * costFactor(r.resolvedProvider()) + fixedAmount(r.resolvedProvider());
    }

    private Double unitCost(String servedBy, long units, java.util.function.Function<com.llmate.routing.ModelCatalog.Info, Double> price,
            double perUnits) {
        int slash = servedBy == null ? -1 : servedBy.indexOf('/');
        if (slash < 0) {
            return null;
        }
        var r = new ProviderResolution(null, servedBy.substring(0, slash), servedBy.substring(slash + 1));
        Double p = infoOf(r).map(price).orElse(null);
        return p == null ? null : p * units / perUnits * costFactor(r.resolvedProvider()) + fixedAmount(r.resolvedProvider());
    }

    double costFactor(String provider) {
        var adj = props.getRouting().getCostAdjustments();
        var a = adj.getOrDefault(provider, adj.get("global"));
        return a == null ? 1d : CostCalculator.factor(a.getDiscount(), a.getMargin());
    }

    /** The configured fixed amount per priced call of the provider (or {@code global}); 0 when none. */
    double fixedAmount(String provider) {
        var adj = props.getRouting().getCostAdjustments();
        var a = adj.getOrDefault(provider, adj.get("global"));
        return a == null ? 0d : a.getFixedAmount();
    }

    /** Applies the configured discount and margin, then the fixed amount, of the provider (or {@code global}) to a computed cost. */
    CostCalculator.Cost adjusted(String provider, CostCalculator.Cost c) {
        if (c == null) {
            return null;
        }
        double f = costFactor(provider);
        CostCalculator.Cost scaled = f == 1d ? c : c.scaled(f);
        double fixed = fixedAmount(provider);
        return fixed == 0d ? scaled : scaled.plus(fixed);
    }

    /** Cost of a response from the price of the deployment / model that served it; null when unpriced. */
    Double costOf(ProviderResolution served, LlmChatResponse r, LlmChatRequest request) {
        String tenant = request.getTenantId();
        var c = adjusted(served.resolvedProvider(), computed(router.deployments().price(served).orElse(null), r.getUsage()));
        if (c == null) {
            return null;
        }
        metrics.cost(served.resolvedProvider(), served.resolvedModel(), c.total(), tenant);
        recordSpend(served, c.total());
        recordRequestSpend(request, c.total());
        return c.total();
    }

    /** Reference request the baseline is ranked on (LiteLLM {@code savings_baseline}): 20k prompt, 19k cache read, 1k cache write, 1k output. */
    private static final com.llmate.model.LlmUsage REFERENCE = new com.llmate.model.LlmUsage(20_000, 1_000, 21_000, 19_000, 1_000);

    private volatile java.util.Optional<ProviderResolution> baseline;

    /**
     * The counterfactual of a complexity-routed call (LiteLLM {@code savings_baseline}): the priciest deployment, on the
     * reference request, of the hardest configured tier. Resolved once (the model list is fixed at startup); empty when
     * no complexity tiers are set or nothing in the tier is priced.
     */
    java.util.Optional<ProviderResolution> baseline() {
        var b = baseline;
        if (b == null) {
            b = resolveBaseline();
            baseline = b;
        }
        return b;
    }

    private java.util.Optional<ProviderResolution> resolveBaseline() {
        String target = com.llmate.routing.ComplexityRouter.modelFor(
                com.llmate.routing.ComplexityRouter.Tier.REASONING, props.getRouting().getComplexityTiers());
        if (target == null) {
            return java.util.Optional.empty();
        }
        java.util.List<ProviderResolution> candidates = new java.util.ArrayList<>();
        if (router.deployments().isGroup(target)) {
            for (var d : router.deployments().deployments(target)) {
                candidates.add(new ProviderResolution(null, d.id(), d.model()));
            }
        } else if (target.indexOf('/') > 0) {
            candidates.add(new ProviderResolution(null, target.substring(0, target.indexOf('/')),
                    target.substring(target.indexOf('/') + 1)));
        }
        return candidates.stream()
                .map(c -> new java.util.AbstractMap.SimpleEntry<>(c, adjusted(c.resolvedProvider(),
                        CostCalculator.of(router.deployments().price(c).orElse(null), REFERENCE))))
                .filter(e -> e.getValue() != null && e.getValue().total() > 0)
                .max(java.util.Comparator.comparingDouble(e -> e.getValue().total()))
                .map(java.util.Map.Entry::getKey);
    }

    /**
     * Savings of a complexity-routed call: what the same usage would have cost on the baseline minus what it cost.
     * Null when the call was not routed by the complexity router or no baseline is priced; also counted in the
     * {@code llmate.router.savings} metric.
     */
    Double savingsOf(LlmChatRequest request, com.llmate.model.LlmUsage usage, Double actual) {
        if (request.getComplexityTier() == null || actual == null || usage == null) {
            return null;
        }
        var b = baseline().orElse(null);
        if (b == null) {
            return null;
        }
        var base = adjusted(b.resolvedProvider(), CostCalculator.of(router.deployments().price(b).orElse(null), usage));
        if (base == null) {
            return null;
        }
        double saved = base.total() - actual;
        metrics.savings(request.getComplexityTier(), saved);
        return saved;
    }

    /** Adds the cost of a non-chat call (embedding, image, speech) to the budget windows of the target behind {@code servedBy}. */
    void recordSpendOfServed(String servedBy, Double cost) {
        int slash = servedBy == null ? -1 : servedBy.indexOf('/');
        if (cost == null || cost <= 0 || slash < 0) {
            return;
        }
        recordSpend(new ProviderResolution(null, servedBy.substring(0, slash), servedBy.substring(slash + 1)), cost);
    }

    /** Adds the cost to the tenant and tag windows of the request. */
    void recordRequestSpend(LlmChatRequest request, double cost) {
        var b = router.deployments().budgets();
        if (!b.isEmpty()) {
            b.recordNames(com.llmate.routing.Budgets.requestNames(request.getTenantId(), router.effectiveTags(request)), cost);
        }
    }

    /** A request whose tenant or tag budget is used up is refused (429) before it is routed. */
    /**
     * A request whose tenant or tag budget is used up is refused (429) before it is routed. A request whose projected
     * cost (estimated prompt tokens and {@code max_tokens} at the primary target's price, LiteLLM's projection) is more
     * than what is left of a budget is refused too; unpriced targets are not projected.
     */
    void checkRequestBudget(LlmChatRequest request, java.util.function.Supplier<ProviderResolution> primary) {
        var b = router.deployments().budgets();
        if (b.isEmpty()) {
            return;
        }
        List<String> names = com.llmate.routing.Budgets.requestNames(request.getTenantId(), router.effectiveTags(request));
        String over = b.firstOver(names);
        if (over != null) {
            throw new com.llmate.exception.LlmBudgetExceededException("Budget exceeded for " + over);
        }
        double projected = projectedCost(request, primary);
        if (projected <= 0) {
            return;
        }
        for (String name : names) {
            double left = b.remaining(name);
            if (projected > left) {
                throw new com.llmate.exception.LlmBudgetExceededException("Budget exceeded for " + name
                        + ": projected cost " + projected + " is more than the " + left + " left");
            }
        }
    }

    /** Projected cost of the request at the primary target's price; 0 when no target or no price is known. */
    private double projectedCost(LlmChatRequest request, java.util.function.Supplier<ProviderResolution> primary) {
        ProviderResolution p;
        try {
            p = primary.get();
        } catch (RuntimeException e) {
            return 0; // no route: the routing call reports it
        }
        if (p == null) {
            return 0;
        }
        var price = router.deployments().price(p).orElse(null);
        int prompt = com.llmate.routing.ContextWindowCheck.estimateTokens(request, p.resolvedModel());
        int out = request.getMaxTokens() == null ? 0 : request.getMaxTokens();
        CostCalculator.Cost c = adjusted(p.resolvedProvider(), CostCalculator.of(price, LlmUsage.of(prompt, out)));
        return c == null ? 0 : c.total();
    }

    /** Adds the cost of a served call to the budget windows of its provider and deployment. */
    void recordSpend(ProviderResolution served, double cost) {
        var b = router.deployments().budgets();
        if (b.isEmpty()) {
            return;
        }
        var d = router.deployments().deploymentOf(served);
        b.record(d.map(Deployment::providerType).orElse(served.resolvedProvider()), d.map(Deployment::id).orElse(served.resolvedProvider()), cost);
    }


    Optional<com.llmate.routing.ModelCatalog.Info> infoOf(ProviderResolution t) {
        return router.deployments().deploymentOf(t).flatMap(router.deployments()::info)
                .or(() -> router.deployments().catalog().find(t.resolvedProvider(), t.resolvedModel()));
    }
}
