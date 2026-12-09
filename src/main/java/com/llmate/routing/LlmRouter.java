package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmNoProviderFoundException;
import com.llmate.model.LlmChatRequest;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import com.llmate.exception.LlmFailureKind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Routes an {@link LlmChatRequest} to a concrete provider adapter + model.
 *
 * <h3>Resolution order (first match wins):</h3>
 * <ol>
 * <li><b>LiteLLM-style shorthand</b> — {@code "openai/gpt-4o-mini"} in the
 * model field</li>
 * <li><b>Named alias</b> — {@code "fast"}, {@code "smart"}, {@code "local"}
 * resolved from {@code llmate.routing.aliases.*}</li>
 * <li><b>Explicit fields</b> — {@code provider} + {@code model} fields both
 * set</li>
 * <li><b>Fallback chain</b> — {@code llmate.routing.fallbacks[*]}, first
 * available</li>
 * <li><b>Global default</b> —
 * {@code llmate.routing.default-provider/model}</li>
 * </ol>
 *
 * <h3>Example routing table (application.properties):</h3>
 * 
 * <pre>
 * llmate.routing.aliases.fast    = openai/gpt-4o-mini
 * llmate.routing.aliases.smart   = anthropic/claude-3-5-sonnet-20241022
 * llmate.routing.aliases.local   = ollama/llama3.2
 * llmate.routing.aliases.powerful = openai/gpt-4o
 * llmate.routing.fallbacks[0]    = openai/gpt-4o-mini
 * llmate.routing.fallbacks[1]    = ollama/llama3.2
 * llmate.routing.default-provider = openai
 * llmate.routing.default-model    = gpt-4o-mini
 * </pre>
 */
@Component
public class LlmRouter {

    private static final Logger log = LoggerFactory.getLogger(LlmRouter.class);

    private final ProviderRegistry registry;
    private final LlmateProperties props;
    private final FallbackChains fallbackChains;
    private final DeploymentRegistry deployments;
    /** Tells whether a {@code provider/model} key is cooling down (set by the gateway; none by default). */
    private volatile java.util.function.Predicate<String> coolingDown = k -> false;

    public LlmRouter(ProviderRegistry registry, LlmateProperties props) {
        this(registry, props, DeploymentRegistry.empty());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public LlmRouter(ProviderRegistry registry, LlmateProperties props, DeploymentRegistry deployments) {
        this.registry = registry;
        this.props = props;
        this.fallbackChains = new FallbackChains(props);
        this.deployments = deployments;
        this.deployments.stats().onEnd(admission::signal);
    }

    public DeploymentRegistry deployments() {
        return deployments;
    }

    public void setCoolingDownCheck(java.util.function.Predicate<String> check) {
        this.coolingDown = check == null ? k -> false : check;
    }

    /** Logs malformed chain entries at startup; with {@code strict-resolution=true} refuses to start. */
    @jakarta.annotation.PostConstruct
    void validateAtStartup() {
        props.getRouting().getQualityRouters().keySet().forEach(this::qualityRouterFor);
        props.getRouting().getAdaptiveRouters().keySet().forEach(this::adaptiveRouterFor);
        if (props.getRouting().isLar1()) {
            Lar1.checkThresholds(props.getRouting());
        }
        List<String> problems = validateChains();
        problems.forEach(p -> log.warn("LLMate routing config: {}", p));
        if (!problems.isEmpty() && props.getRouting().isStrictResolution()) {
            throw new IllegalStateException("Invalid fallback chains: " + problems);
        }
    }

    private final AdmissionQueue admission = new AdmissionQueue();

    public AdmissionQueue admission() {
        return admission;
    }

    /**
     * With {@code llmate.routing.queue.enabled}, waits (priority order) while every deployment of the requested model
     * group is at a soft cap, instead of going to a saturated one. 400 on a bad {@code providerOptions.priority}, 429 when
     * the wait runs out. Does nothing for a plain provider/model target.
     */
    public void admit(LlmChatRequest request) {
        Admission a = admissionOf(request);
        if (a == null) {
            return;
        }
        try {
            admission.await(a.line(), a.priority(), a.maxWaitMs(), a.blocked());
        } catch (AdmissionQueue.TimedOut e) {
            throw new com.llmate.exception.LlmRateLimitException(e.getMessage());
        }
    }

    /**
     * As {@link #admit}, without holding a thread while queued: the returned Mono completes when the request may go
     * and fails with a 429 when the wait ran out. Used by the streaming endpoints.
     */
    public Mono<Void> admitAsync(LlmChatRequest request) {
        return Mono.defer(() -> {
            Admission a = admissionOf(request);
            if (a == null) {
                return Mono.empty();
            }
            return admission.awaitAsync(a.line(), a.priority(), a.maxWaitMs(), a.blocked())
                    .onErrorMap(AdmissionQueue.TimedOut.class, e -> new com.llmate.exception.LlmRateLimitException(e.getMessage()));
        });
    }

    /** One request's place in a model group's wait line; null when the request is not queued at all. */
    private record Admission(String line, int priority, long maxWaitMs, java.util.function.BooleanSupplier blocked) {
    }

    private Admission admissionOf(LlmChatRequest request) {
        var q = props.getRouting().getQueue();
        if (!q.isEnabled() || request.getProvider() != null || !deployments.isGroup(request.getModel())) {
            return null;
        }
        int priority;
        try {
            priority = AdmissionQueue.priorityOf(
                    request.getProviderOptions() == null ? null : request.getProviderOptions().get("priority"), q.getDefaultPriority());
        } catch (IllegalArgumentException e) {
            throw new com.llmate.exception.LlmException(com.llmate.exception.LlmErrorCode.LLM_BAD_REQUEST, "providerOptions." + e.getMessage());
        }
        long wait = q.getMaxWait() == null ? 0 : q.getMaxWait().toMillis();
        Object t = request.getProviderOptions() == null ? null : request.getProviderOptions().get("timeout");
        if (t instanceof Number n && n.doubleValue() > 0) {
            wait = Math.min(wait, (long) (n.doubleValue() * 1000));
        }
        Set<String> tags = effectiveTags(request);
        String group = request.getModel();
        return new Admission(group.toLowerCase(Locale.ROOT), priority, wait,
                () -> deployments.groupBlocked(group, coolingDown, tags));
    }

    /**
     * Same wait for a non-chat call (embeddings, images, speech, moderation) on a model group, at the default priority;
     * {@code timeoutSeconds} (the request's own timeout) caps the wait. Does nothing for a plain provider/model target.
     */
    public void admitOp(String provider, String group, Double timeoutSeconds, Set<String> tags) {
        var q = props.getRouting().getQueue();
        if (!q.isEnabled() || provider != null || group == null || !deployments.isGroup(group)) {
            return;
        }
        long wait = q.getMaxWait() == null ? 0 : q.getMaxWait().toMillis();
        if (timeoutSeconds != null && timeoutSeconds > 0) {
            wait = Math.min(wait, (long) (timeoutSeconds * 1000));
        }
        Set<String> effective = effectiveTags(tags);
        try {
            admission.await(group.toLowerCase(Locale.ROOT), q.getDefaultPriority(), wait,
                    () -> deployments.groupBlocked(group, coolingDown, effective));
        } catch (AdmissionQueue.TimedOut e) {
            throw new com.llmate.exception.LlmRateLimitException(e.getMessage());
        }
    }

    public FallbackChains fallbackChains() {
        return fallbackChains;
    }

    public ProviderResolution resolve(LlmChatRequest request) {
        ProviderResolution r = resolveUnfiltered(request);
        if (deployments.serves(r.resolvedProvider(), com.llmate.model.LlmCapability.CHAT)) {
            return r;
        }
        // the pick excludes chat in its supported-endpoints: first sibling of the group that serves chat
        return deployments.siblings(r, effectiveTags(request)).stream()
                .filter(x -> deployments.serves(x.resolvedProvider(), com.llmate.model.LlmCapability.CHAT))
                .findFirst().orElse(r);
    }

    private ProviderResolution resolveUnfiltered(LlmChatRequest request) {
        return deployments.withAllowedRegion(allowedRegion(request), () -> deployments.withRequestSize(
                ContextWindowCheck.estimateTokens(request),
                request.getMaxTokens() == null ? 0 : request.getMaxTokens(), () -> resolveSized(request)));
    }

    /** Per-request {@code providerOptions.allowed_model_region} (LiteLLM {@code allowed_model_region}), trimmed; null when absent or blank. */
    static String allowedRegion(LlmChatRequest request) {
        Object v = request.getProviderOptions() == null ? null : request.getProviderOptions().get("allowed_model_region");
        if (v == null || v.toString().isBlank()) {
            return null;
        }
        return v.toString().trim();
    }

    private ProviderResolution resolveSized(LlmChatRequest request) {
        SelectionStrategy override = requestStrategy(request);
        Set<String> tags = effectiveTags(request);
        Map<String, Double> weights = requestWeights(request);
        String session = affinityKey(request);
        if (session != null && request.getProvider() == null
                && deployments.isGroup(request.getModel())) {
            Optional<ProviderResolution> pinned = deployments.pinned(request.getModel(), session, coolingDown, tags);
            ProviderResolution r = pinned.isPresent() ? pinned.get()
                    : deployments.pick(request.getModel(), coolingDown, override, tags, weights).orElseThrow();
            // a prompt-prefix pin is written only after a call that used the provider's cache (see rePin)
            if (!session.startsWith(DeploymentRegistry.PROMPT_KEY)) {
                deployments.pin(request.getModel(), session, r);
            }
            return r;
        }
        if ((override != null || !tags.isEmpty() || !weights.isEmpty()) && request.getProvider() == null && deployments.isGroup(request.getModel())) {
            return deployments.pick(request.getModel(), coolingDown, override, tags, weights).orElseThrow();
        }
        return resolve(request.getProvider(), request.getModel());
    }

    private volatile List<PreRoutingHook> hooks = List.of();

    /** Spring injects every {@link PreRoutingHook} bean (none is required). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPreRoutingHooks(List<PreRoutingHook> hooks) {
        this.hooks = hooks == null ? List.of() : List.copyOf(hooks);
    }

    /**
     * Pre-routing hook: a request for the complexity trigger model gets the model of its complexity tier. Other
     * requests (or a disabled / unconfigured router) are returned unchanged.
     */
    public LlmChatRequest preRoute(LlmChatRequest request) {
        if (request.getProvider() == null) {
            for (PreRoutingHook hook : hooks) {
                Optional<String> target = hook.route(request);
                if (target.isPresent() && !target.get().isBlank()) {
                    log.debug("Router [pre-routing hook]: '{}' -> {}", request.getModel(), target.get());
                    return request.withProviderAndModel(null, target.get().trim());
                }
            }
        }
        var routing = props.getRouting();
        if (request.getProvider() == null && request.getModel() != null && !routing.getAutoRouters().isEmpty()) {
            AutoRouter auto = autoRouterFor(request.getModel());
            if (auto != null) {
                var d = auto.route(ComplexityRouter.lastUserText(request));
                log.debug("Router [auto '{}']: route={} score={} -> {}{}", auto.name(), d.route(), d.score(), d.model(),
                        d.failed() ? " (embedding failed, default model)" : "");
                var l = autoListener;
                if (l != null) {
                    l.accept(auto.name(), d.failed() ? "error" : d.route() == null ? "default" : d.route());
                }
                if (d.model() == null || d.model().isBlank()) {
                    throw new com.llmate.exception.LlmException(com.llmate.exception.LlmErrorCode.LLM_BAD_REQUEST,
                            "Auto router '" + auto.name() + "' matched no route and has no default-model");
                }
                return request.withProviderAndModel(null, d.model().trim());
            }
        }
        if (request.getProvider() == null && request.getModel() != null && !routing.getQualityRouters().isEmpty()) {
            QualityRouter quality = qualityRouterFor(request.getModel());
            if (quality != null) {
                return routeByQuality(request, quality, routing);
            }
        }
        if (request.getProvider() == null && request.getModel() != null && !routing.getAdaptiveRouters().isEmpty()) {
            AdaptiveRouter adaptive = adaptiveRouterFor(request.getModel());
            if (adaptive != null) {
                String target = adaptive.route(request);
                if (target == null || target.isBlank()) {
                    throw new com.llmate.exception.LlmException(com.llmate.exception.LlmErrorCode.LLM_BAD_REQUEST,
                            "Adaptive router '" + adaptive.name() + "': no model reaches the requested min_quality_tier and there is no default-model");
                }
                return request.withProviderAndModel(null, target.trim());
            }
        }
        if (!routing.isComplexityEnabled() || request.getProvider() != null || request.getModel() == null
                || !request.getModel().equalsIgnoreCase(routing.getComplexityModel())) {
            return request;
        }
        String prompt = ComplexityRouter.lastUserTexts(request, routing.getComplexityLastMessages());
        String sid = routing.isComplexitySessionAffinity() ? sessionId(request) : null;
        ComplexityRouter.Tier tier = sid == null ? null : complexityPins.get(sid, routing.getComplexitySessionAffinityTtl());
        if (tier == null) {
            tier = classifyComplexity(request, prompt, routing);
            if (routing.isComplexityStallEscalation() && request.getMessages() != null
                    && ComplexityRouter.stalled(request.getMessages(), routing.getComplexityStallWindow(),
                            routing.getComplexityStallRepeatThreshold())) {
                var up = ComplexityRouter.escalate(tier, routing.getComplexityTiers());
                if (up != tier) {
                    log.debug("Router [complexity]: stall escalation {} -> {}", tier, up);
                }
                tier = up;
            }
            if (sid != null) {
                complexityPins.put(sid, tier, routing.getComplexitySessionAffinityTtl());
            }
        }
        String model = ComplexityRouter.modelFor(tier, routing.getComplexityTiers());
        if (model == null) {
            return request;
        }
        if (routing.isComplexityModalityRouting() && needsModality(request) && !acceptsModality(model, request)) {
            ComplexityRouter.Tier up = null;
            String upModel = null;
            for (var t : ComplexityRouter.Tier.values()) {
                String m = t.ordinal() <= tier.ordinal() ? null : routing.getComplexityTiers().get(t.name().toLowerCase(java.util.Locale.ROOT));
                if (m != null && !m.isBlank() && acceptsModality(m.trim(), request)) {
                    up = t;
                    upModel = m.trim();
                    break;
                }
            }
            String dflt = routing.getComplexityDefaultModel();
            if (up != null) {
                log.debug("Router [complexity]: modality escalation {} -> {}", tier, up);
                tier = up;
                model = upModel;
            } else if (dflt != null && !dflt.isBlank() && acceptsModality(dflt.trim(), request)) {
                log.debug("Router [complexity]: modality default model {}", dflt);
                model = dflt.trim();
                tier = null;
            } else {
                throw new com.llmate.exception.LlmException(com.llmate.exception.LlmErrorCode.LLM_BAD_REQUEST,
                        "Complexity router " + routing.getComplexityModel() + " received a request with image or audio input, but "
                                + "no model at or above the decided tier accepts it. Add a capable model to a higher tier, "
                                + "set complexity-default-model, or remove the media.");
            }
        }
        log.debug("Router [complexity]: '{}' -> {} -> {}", request.getModel(), tier, model);
        var routed = request.withProviderAndModel(null, model);
        if (tier != null) {
            String tierName = tier.name().toLowerCase(java.util.Locale.ROOT);
            var l = complexityListener;
            if (l != null) {
                l.accept(tierName);
            }
            routed.setComplexityTier(tierName);
        }
        return routed;
    }

    private static boolean needsModality(LlmChatRequest request) {
        return request.getMessages() != null
                && request.getMessages().stream().anyMatch(m -> m.hasImages() || m.hasAudio());
    }

    /**
     * True when {@code model} (a group, alias or provider/model) can take the request's images and audio: for a group,
     * when any deployment can; a model with no catalogue entry or an unresolvable name stays routable.
     */
    private boolean acceptsModality(String model, LlmChatRequest request) {
        java.util.List<java.util.Optional<ModelCatalog.Info>> infos = new java.util.ArrayList<>();
        try {
            if (deployments.isGroup(model)) {
                for (var d : deployments.deployments(model)) {
                    infos.add(deployments.info(d));
                }
            } else {
                var r = resolve(null, model);
                infos.add(deployments.deploymentOf(r).flatMap(deployments::info)
                        .or(() -> deployments.catalog().find(r.resolvedProvider(), r.resolvedModel())));
            }
        } catch (RuntimeException e) {
            return true;
        }
        return infos.isEmpty() || infos.stream().anyMatch(i -> i.isEmpty() || CapabilityCheck.missing(request, i.get()).stream()
                .noneMatch(c -> c.equals("vision") || c.equals("audio")));
    }

    /** Complexity pins of sessions (in process): session id to tier, expiring after the idle TTL, refreshed on use. */
    private final ComplexityPins complexityPins = new ComplexityPins(System::currentTimeMillis);

    /** The tier of a request: the local scorer, or the LLM classifier per {@code complexity-classifier}. */
    private ComplexityRouter.Tier classifyComplexity(LlmChatRequest request, String prompt, LlmateProperties.RoutingConfig routing) {
        String mode = routing.getComplexityClassifier() == null ? "heuristic" : routing.getComplexityClassifier().toLowerCase(java.util.Locale.ROOT);
        boolean gated = mode.equals("heuristic-first") || mode.equals("hybrid"); // these two score with the weighted scorer
        ComplexityRouter.Tier tier;
        boolean ask = mode.equals("llm");
        if (gated || "weighted".equalsIgnoreCase(routing.getComplexityScorer())) {
            var w = new ComplexityRouter.Weighted(routing.getComplexityKeywords(), routing.getComplexityDimensionWeights(),
                    routing.getComplexityScoreBoundaries(), routing.getComplexityReasoningOverrideMinScore());
            var local = ComplexityRouter.classifyLocal(prompt, w, routing.getComplexityKeywordRules());
            tier = local.tier();
            boolean images = request.getMessages() != null && request.getMessages().stream().anyMatch(m -> m.hasImages());
            if (mode.equals("heuristic-first")) {
                ComplexityRouter.Tier max = routing.getComplexityHeuristicFirstMaxTier() == null ? null
                        : ComplexityRouter.parseTier(routing.getComplexityHeuristicFirstMaxTier());
                ask = !ComplexityRouter.decidedCheaply(local, max, images);
            } else if (mode.equals("hybrid")) {
                ask = !ComplexityRouter.decidedByMargin(local, w, routing.getComplexityHybridBoundaryMargin(), images);
            }
        } else {
            tier = ComplexityRouter.classify(prompt, routing.getComplexityBoundaries(), routing.getComplexityKeywordRules(),
                    new ComplexityRouter.Scoring(routing.getComplexityKeywords(), routing.getComplexityWeights()));
        }
        var classifier = complexityClassifier;
        if (classifier != null && ask) {
            try {
                String answer = classifier.apply(prompt);
                var llmTier = ComplexityRouter.parseTier(answer);
                if (llmTier != null) {
                    tier = llmTier;
                } else {
                    log.debug("Router [complexity]: unusable classifier answer '{}', heuristic kept", answer);
                }
            } catch (RuntimeException e) {
                log.debug("Router [complexity]: classifier failed ({}), heuristic kept", e.toString());
            }
        }
        return tier;
    }

    private final java.util.Map<String, AdaptiveRouter> adaptiveRouters = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile com.llmate.store.SharedStore adaptiveStore;
    private volatile java.util.random.RandomGenerator adaptiveRandom = new java.util.Random();

    /** Shared store for the adaptive routers' learned cells; call before the first adaptive request (null = in process). */
    public void useAdaptiveStore(com.llmate.store.SharedStore store) {
        this.adaptiveStore = store;
    }

    /** Test hook: the random source of Thompson sampling. */
    void setAdaptiveRandom(java.util.random.RandomGenerator r) {
        this.adaptiveRandom = r;
    }

    private AdaptiveRouter adaptiveRouterFor(String model) {
        for (var e : props.getRouting().getAdaptiveRouters().entrySet()) {
            if (e.getKey().equalsIgnoreCase(model)) {
                return adaptiveRouters.computeIfAbsent(e.getKey().toLowerCase(java.util.Locale.ROOT), k -> buildAdaptiveRouter(e.getKey(), e.getValue()));
            }
        }
        return null;
    }

    /** Candidates: the first model-list entry of each available model; {@code quality-tier} must be 1-3. */
    private AdaptiveRouter buildAdaptiveRouter(String name, LlmateProperties.RoutingConfig.AdaptiveRouterConfig c) {
        List<AdaptiveRouter.Candidate> cands = new java.util.ArrayList<>();
        for (String m : c.getAvailableModels()) {
            var x = props.getModelList().stream().filter(y -> m.equalsIgnoreCase(y.getName()) && y.getQualityTier() != null).findFirst()
                    .orElseThrow(() -> new IllegalStateException("adaptive router '" + name + "': available model '" + m
                            + "' has no model-list entry that sets quality-tier"));
            if (x.getQualityTier() < 1 || x.getQualityTier() > 3) {
                throw new IllegalStateException("adaptive router '" + name + "': quality-tier of '" + m + "' must be 1, 2 or 3");
            }
            List<AdaptiveBandit.RequestType> strengths = new java.util.ArrayList<>();
            for (String s : x.getAdaptiveStrengths()) {
                try {
                    strengths.add(AdaptiveRouter.parseType(s));
                } catch (IllegalArgumentException ex) {
                    throw new IllegalStateException("adaptive router '" + name + "': unknown adaptive-strengths value '" + s + "' of '" + m + "'");
                }
            }
            Double cost = x.getInputCostPerMillion() != null ? x.getInputCostPerMillion() : x.getCostPerMillionTokens();
            cands.add(new AdaptiveRouter.Candidate(m, x.getQualityTier(), strengths, cost == null ? 0.0 : cost));
        }
        return new AdaptiveRouter(name, c.getDefaultModel(), c.getQualityWeight(), c.getCostWeight(), cands, adaptiveStore,
                adaptiveRandom, System::currentTimeMillis);
    }

    private final java.util.Map<String, QualityRouter> qualityRouters = new java.util.concurrent.ConcurrentHashMap<>();

    private QualityRouter qualityRouterFor(String model) {
        for (var e : props.getRouting().getQualityRouters().entrySet()) {
            if (e.getKey().equalsIgnoreCase(model)) {
                return qualityRouters.computeIfAbsent(e.getKey().toLowerCase(java.util.Locale.ROOT), k -> buildQualityRouter(e.getKey(), e.getValue()));
            }
        }
        return null;
    }

    /** The candidates are the first model-list entry of each available model that declares a {@code quality-tier}. */
    private QualityRouter buildQualityRouter(String name, LlmateProperties.RoutingConfig.QualityRouterConfig c) {
        List<QualityRouter.Candidate> cands = new java.util.ArrayList<>();
        List<String> missing = new java.util.ArrayList<>();
        for (String m : c.getAvailableModels()) {
            var entry = props.getModelList().stream()
                    .filter(x -> m.equalsIgnoreCase(x.getName()) && x.getQualityTier() != null).findFirst();
            if (entry.isEmpty()) {
                missing.add(m);
                continue;
            }
            var x = entry.get();
            cands.add(new QualityRouter.Candidate(m, x.getQualityTier(), x.getRoutingKeywords(), x.getRoutingOrder(),
                    x.getInputCostPerMillion() != null ? x.getInputCostPerMillion() : x.getCostPerMillionTokens()));
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("quality router '" + name + "': available-models without a model-list entry that sets "
                    + "quality-tier: " + missing);
        }
        return new QualityRouter(name, c.getDefaultModel(), c.getComplexityToQuality(), cands);
    }

    private LlmChatRequest routeByQuality(LlmChatRequest request, QualityRouter q, LlmateProperties.RoutingConfig routing) {
        String user = ComplexityRouter.lastUserText(request);
        if (user.isBlank()) {
            if (q.defaultModel() == null) {
                throw new com.llmate.exception.LlmException(com.llmate.exception.LlmErrorCode.LLM_BAD_REQUEST,
                        "Quality router '" + q.name() + "': no user message and no default-model");
            }
            return request.withProviderAndModel(null, q.defaultModel());
        }
        var kw = q.keywordOverride(user);
        if (kw.isPresent()) {
            log.debug("Router [quality '{}']: keyword '{}' -> {}", q.name(), kw.get().keyword(), kw.get().model());
            return request.withProviderAndModel(null, kw.get().model());
        }
        ComplexityRouter.Tier tier = classifyComplexity(request, ComplexityRouter.lastUserTexts(request, routing.getComplexityLastMessages()), routing);
        Integer quality = q.qualityOf(tier);
        if (quality == null) {
            throw new com.llmate.exception.LlmException(com.llmate.exception.LlmErrorCode.LLM_BAD_REQUEST,
                    "Quality router '" + q.name() + "': complexity tier '" + tier.name().toLowerCase(java.util.Locale.ROOT)
                            + "' is not in complexity-to-quality");
        }
        String model = q.modelForTier(quality);
        if (model == null) {
            throw new com.llmate.exception.LlmException(com.llmate.exception.LlmErrorCode.LLM_BAD_REQUEST,
                    "Quality router '" + q.name() + "': no model for quality tier " + quality + " and no default-model");
        }
        log.debug("Router [quality '{}']: {} -> quality {} -> {}", q.name(), tier, quality, model);
        return request.withProviderAndModel(null, model);
    }

    private volatile AutoRouter.Embedder embedder;
    private volatile java.util.function.BiConsumer<String, String> autoListener;
    private final java.util.Map<String, AutoRouter> autoRouters = new java.util.concurrent.ConcurrentHashMap<>();

    /** The embedding call of the auto routers (set by the gateway, which routes it like any embedding). */
    public void setEmbedder(AutoRouter.Embedder e) {
        this.embedder = e;
    }

    /** Called with (router name, route or {@code default} / {@code error}) each time an auto router routes a call. */
    public void setAutoRouteListener(java.util.function.BiConsumer<String, String> l) {
        this.autoListener = l;
    }

    private AutoRouter autoRouterFor(String model) {
        for (var e : props.getRouting().getAutoRouters().entrySet()) {
            if (e.getKey().equalsIgnoreCase(model)) {
                return autoRouters.computeIfAbsent(e.getKey().toLowerCase(java.util.Locale.ROOT), k -> {
                    var c = e.getValue();
                    return new AutoRouter(e.getKey(), c.getEmbeddingModel(), c.getDefaultModel(), c.getMaxInputChars(),
                            c.getRoutes().stream().map(r -> new AutoRouter.Route(r.getTarget(), r.getUtterances(),
                                    r.getThreshold())).toList(),
                            (m, texts) -> {
                                var emb = embedder;
                                if (emb == null) {
                                    throw new IllegalStateException("no embedder wired");
                                }
                                return emb.embed(m, texts);
                            });
                });
            }
        }
        return null;
    }

    private volatile java.util.function.Consumer<String> complexityListener;
    private volatile java.util.function.Function<String, String> complexityClassifier;

    /** The LLM classifier ({@code classifier=llm}): prompt to the raw answer; may throw, then the heuristic stays. */
    public void setComplexityClassifier(java.util.function.Function<String, String> f) {
        this.complexityClassifier = f;
    }

    /** Called with the tier name ({@code simple}, {@code medium}...) each time the complexity router routes a call. */
    public void setComplexityListener(java.util.function.Consumer<String> l) {
        this.complexityListener = l;
    }

    /** {@code providerOptions.session_id}, or null. */
    public static String sessionId(LlmChatRequest request) {
        Object v = request.getProviderOptions() == null ? null : request.getProviderOptions().get("session_id");
        return v == null || v.toString().isBlank() ? null : v.toString().trim();
    }

    /**
     * The key a request is pinned by: its {@code session_id} (session affinity on), else the hash of its prompt prefix
     * (prompt-cache affinity on, prefix long enough), else null.
     */
    public String affinityKey(LlmChatRequest request) {
        String s = sessionId(request);
        if (s != null && deployments.affinityKindEnabled(request.getModel(), "session")) {
            return s;
        }
        String byPrompt = promptAffinityKey(request);
        if (byPrompt != null) {
            return byPrompt;
        }
        // the tenant is the coarsest key: it only applies when neither a session nor a long prompt prefix does
        String tenant = request.getTenantId();
        if (tenant != null && !tenant.isBlank() && deployments.affinityKindEnabled(request.getModel(), "tenant")) {
            return DeploymentRegistry.TENANT_KEY + tenant.trim();
        }
        return null;
    }

    private String promptAffinityKey(LlmChatRequest request) {
        if (!deployments.affinityKindEnabled(request.getModel(), "prompt-caching") || request.getMessages() == null || request.getMessages().size() < 2) {
            return null;
        }
        var msgs = request.getMessages();
        int chars = 0;
        var md = newDigest();
        for (int i = 0; i < msgs.size() - 1; i++) {
            var m = msgs.get(i);
            String c = m.getContent() == null ? "" : m.getContent();
            chars += c.length();
            md.update((m.getRole() + "\u0000" + c + "\u0000").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        Integer minTokens = props.getRouting().getPromptCacheMinTokens();
        if (minTokens != null) {
            Integer family = promptCacheMinTokensOf(request.getModel());
            int need = minTokens == 0 ? (family == null ? Integer.MAX_VALUE : family) : minTokens;
            if (need == Integer.MAX_VALUE) {
                return null; // no provider minimum known for this family
            }
            int tokens = ContextWindowCheck.estimateTokens(LlmChatRequest.builder().model(request.getModel())
                    .messages(msgs.subList(0, msgs.size() - 1)).build(), request.getModel());
            if (tokens < need) {
                return null;
            }
        } else if (chars < props.getRouting().getPromptCacheMinChars()) {
            return null;
        }
        return DeploymentRegistry.PROMPT_KEY + java.util.HexFormat.of().formatHex(md.digest());
    }

    /** A provider's minimum cacheable prefix in tokens, by model family; null when unknown. */
    static Integer promptCacheMinTokensOf(String model) {
        if (model == null) {
            return null;
        }
        String m = model.toLowerCase(java.util.Locale.ROOT);
        if (m.startsWith("claude-haiku")) {
            return 2048;
        }
        if (m.startsWith("claude")) {
            return 1024;
        }
        return ContextWindowCheck.openAiFamily(m) ? 1024 : null;
    }

    private static java.security.MessageDigest newDigest() {
        try {
            return java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** After a call: pins the session to the deployment that served it (re-pin on failover). */
    public void rePin(LlmChatRequest request, ProviderResolution served) {
        String session = affinityKey(request);
        if (session != null && served != null && served.group() != null && request.getProvider() == null) {
            deployments.pin(served.group(), session, served);
        }
    }

    /**
     * After a successful call: as {@link #rePin(LlmChatRequest, ProviderResolution)}, but a prompt-prefix pin is written
     * only when the usage shows provider cache tokens (read or written). A deployment that caches nothing gains nothing
     * from the pin, so the next request with that prefix is free to go anywhere.
     */
    public void rePin(LlmChatRequest request, ProviderResolution served, com.llmate.model.LlmUsage usage) {
        String session = affinityKey(request);
        if (session != null && session.startsWith(DeploymentRegistry.PROMPT_KEY)
                && (usage == null || usage.getCachedTokens() + usage.getCacheCreationTokens() == 0)) {
            return;
        }
        rePin(request, served);
    }

    /** Request tags, else the configured default tags (lower case). */
    public Set<String> effectiveTags(LlmChatRequest request) {
        Set<String> tags = withDefaultTags(routable(requestTags(request)));
        if (props.getRouting().isLar1()) {
            tags = new HashSet<>(tags);
            tags.add(Lar1.TAG_PREFIX + Lar1.classify(request.getProviderOptions() == null ? null
                    : request.getProviderOptions().get("lar1"), props.getRouting()));
        }
        return tags;
    }

    /**
     * With {@code llmate.routing.tag-routing-prefix} set, only the tags starting with it route, the prefix stripped
     * (LiteLLM {@code tag_routing_prefix}); the others are metadata. Without it, every tag routes.
     */
    Set<String> routable(Set<String> tags) {
        String prefix = props.getRouting().getTagRoutingPrefix();
        if (prefix == null || prefix.isEmpty() || tags.isEmpty()) {
            return tags;
        }
        Set<String> out = new HashSet<>();
        for (String t : tags) {
            if (t.startsWith(prefix) && t.length() > prefix.length()) {
                out.add(t.substring(prefix.length()));
            }
        }
        return out;
    }

    /** Tags given as a plain list (non-chat endpoints), normalised, else the configured default tags. */
    public Set<String> effectiveTags(Collection<String> given) {
        Set<String> t = new HashSet<>();
        if (given != null) {
            for (String g : given) {
                if (g != null && !g.isBlank()) {
                    t.add(g.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        return withDefaultTags(routable(t));
    }

    private Set<String> withDefaultTags(Set<String> tags) {
        if (tags.isEmpty()) {
            for (String t : props.getRouting().getDefaultTags()) {
                if (t != null && !t.isBlank()) {
                    tags = new HashSet<>(tags);
                    tags.add(t.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        return tags;
    }

    /** Per-request {@code providerOptions.router_weights}: deployment id to weight (>= 0); bad entries are 400. */
    static Map<String, Double> requestWeights(LlmChatRequest request) {
        Object v = request.getProviderOptions() == null ? null : request.getProviderOptions().get("router_weights");
        if (v == null) {
            return Map.of();
        }
        if (!(v instanceof Map<?, ?> m)) {
            throw new com.llmate.exception.LlmException(com.llmate.exception.LlmErrorCode.LLM_BAD_REQUEST,
                    "providerOptions.router_weights must be a map of deployment id to weight");
        }
        Map<String, Double> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            try {
                double w = Double.parseDouble(String.valueOf(e.getValue()));
                if (w < 0 || Double.isNaN(w)) {
                    throw new NumberFormatException();
                }
                out.put(String.valueOf(e.getKey()).toLowerCase(Locale.ROOT), w);
            } catch (NumberFormatException ex) {
                throw new com.llmate.exception.LlmException(com.llmate.exception.LlmErrorCode.LLM_BAD_REQUEST,
                        "providerOptions.router_weights['" + e.getKey() + "'] must be a number >= 0");
            }
        }
        return out;
    }

    /** Per-request {@code providerOptions.tags} (a list or a comma-separated string), lower case; empty when absent. */
    static Set<String> requestTags(LlmChatRequest request) {
        Object v = request.getProviderOptions() == null ? null : request.getProviderOptions().get("tags");
        if (v == null) {
            return Set.of();
        }
        Collection<?> items = v instanceof Collection<?> c ? c : Arrays.asList(v.toString().split(","));
        Set<String> out = new HashSet<>();
        for (Object o : items) {
            if (o != null && !o.toString().isBlank()) {
                out.add(o.toString().trim().toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    /**
     * Per-request {@code providerOptions.routing_strategy} (LiteLLM per-request strategy), or null. Applies to the
     * primary pick of a model group only; fallback targets use their group's own strategy. Unknown name: 400.
     */
    static SelectionStrategy requestStrategy(LlmChatRequest request) {
        Object v = request.getProviderOptions() == null ? null : request.getProviderOptions().get("routing_strategy");
        if (v == null || v.toString().isBlank()) {
            return null;
        }
        try {
            return SelectionStrategy.parse(v.toString());
        } catch (IllegalStateException e) {
            throw new com.llmate.exception.LlmException(com.llmate.exception.LlmErrorCode.LLM_BAD_REQUEST,
                    "providerOptions.routing_strategy: unknown '" + v
                            + "', supported: simple-shuffle, least-busy, latency-based-routing, usage-based-routing");
        }
    }

    /** Resolution on the (provider, model) pair alone: shared by chat and the non-chat endpoints. */
    /** As {@link #resolve(String, String)}; a model group named without provider is picked among {@code tags}. */
    public ProviderResolution resolve(String requestedProvider, String requestedModel, Set<String> tags) {
        if (tags != null && !tags.isEmpty() && (requestedProvider == null || requestedProvider.isBlank())
                && requestedModel != null && deployments.isGroup(requestedModel)) {
            return deployments.pick(requestedModel, coolingDown, null, tags, Map.of()).orElseThrow();
        }
        return resolve(requestedProvider, requestedModel);
    }

    public ProviderResolution resolve(String requestedProvider, String requestedModel) {
        String provider = requestedProvider == null || requestedProvider.isBlank() ? null
                : requestedProvider.trim().toLowerCase(Locale.ROOT);
        String model = requestedModel == null || requestedModel.isBlank() ? null : requestedModel;
        LlmateProperties.RoutingConfig routing = props.getRouting();

        // ── Step -2: implicit deployment of a "provider/model" shorthand (opt-in) ──
        if (provider == null && model != null && routing.isImplicitDeployments() && model.indexOf('/') > 0
                && !deployments.isGroup(model)) {
            String prefix = model.substring(0, model.indexOf('/')).toLowerCase(Locale.ROOT);
            if (!"google".equals(prefix) && registry.find(prefix).isPresent()) {
                deployments.materializeImplicit(model);
            }
        }

        // ── Step -1: a model group of llmate.model-list (checked first: a group name always wins) ──
        if (provider == null && model != null) {
            Optional<ProviderResolution> g = deployments.pick(model, coolingDown);
            if (g.isPresent()) {
                log.debug("Router [group]: '{}' → {}", requestedModel, g.get().describe());
                return g.get();
            }
        }

        // ── Step -1b: a bare deployment id addresses that exact deployment (LiteLLM specific_deployment) ──
        if (provider == null && model != null) {
            Optional<ProviderResolution> d = deployments.byId(model);
            if (d.isPresent()) {
                log.debug("Router [deployment id]: '{}' → {}", requestedModel, d.get().describe());
                return d.get();
            }
        }

        // ── Step 0: a redundant "provider/" prefix on the model is dropped when provider is explicit ──
        if (provider != null && model != null && model.toLowerCase(Locale.ROOT).startsWith(provider + "/")) {
            model = model.substring(provider.length() + 1);
        }

        // ── Step 0a: normalize Google provider and model prefixes ──
        if ("google".equals(provider)) {
            provider = "googlegenai";
        }
        if (model != null && model.toLowerCase().startsWith("google/")) {
            model = model.substring("google/".length());
            if (provider == null) {
                provider = "googlegenai";
            }
        }

        // ── Step 0b: named alias (before any guessing, so an alias can never be hijacked) ──
        if (provider == null && model != null) {
            String target = findAlias(routing.effectiveAliases(), requestedModel);
            if (target != null && target.contains("/")) {
                String[] parts = target.split("/", 2);
                provider = parts[0].toLowerCase(Locale.ROOT);
                model = parts[1];
                log.debug("Router [alias]: '{}' → {}/{}", requestedModel, provider, model);
            }
        }

        // ── Step 0c: deduce provider from the model name (opt-out: auto-detect-provider=false) ──
        if (routing.isAutoDetectProvider() && model != null && provider == null && !model.contains("/")) {
            provider = deduceProviderFromModel(model);
        }

        // ── Step 1: LiteLLM-style "provider/model" shorthand, or a bare provider id ──
        if (model != null && provider == null) {
            if (model.contains("/")) {
                String[] parts = model.split("/", 2);
                provider = parts[0].toLowerCase(Locale.ROOT);
                model = parts[1];
                log.debug("Router [shorthand]: '{}' → provider={} model={}", requestedModel, provider, model);
            } else if (registry.find(model).isPresent()) {
                provider = model.toLowerCase(Locale.ROOT);
                model = defaultModelFor(provider).orElse("default-model");
                log.debug("Router [implicit provider]: '{}' → provider={} auto-model={}", requestedModel,
                        provider, model);
            }
        }

        // ── Step 2: provider given without a model → that provider's default model ──
        if (provider != null && model == null) {
            model = defaultModelFor(provider).orElse(null);
        }

        // ── Step 3: explicit provider + model lookup ───────────────
        if (provider != null && model != null) {
            Optional<LlmProviderAdapter> adapter = registry.find(provider);
            if (adapter.isPresent()) {
                // the explicit form goes through the same implicit deployment as the shorthand (stats, cooldown, limits)
                if (routing.isImplicitDeployments() && deployments.materializeImplicit(provider + "/" + model)) {
                    Optional<ProviderResolution> via = deployments.pick(provider + "/" + model, coolingDown);
                    if (via.isPresent()) {
                        log.debug("Router [explicit via implicit deployment]: → {}", via.get().describe());
                        return via.get();
                    }
                }
                log.debug("Router [explicit]: → {}/{}", provider, model);
                return new ProviderResolution(adapter.get(), adapter.get().providerId(), model);
            }
            if (routing.isStrictResolution()) {
                throw new LlmNoProviderFoundException(provider, model);
            }
            log.warn("Router: provider '{}' not registered or not enabled — trying fallbacks", provider);
        }

        // ── Step 4: legacy fallback list / "*" chain, first available ──
        for (String entry : defaultChain()) {
            Optional<ProviderResolution> r = resolveTarget(entry);
            if (r.isPresent() && usable(r.get().adapter(), r.get().describe())) {
                log.debug("Router [fallback]: using {}", r.get().describe());
                return r.get();
            }
        }

        // ── Step 5: global default ─────────────────────────────────
        String defProvider = routing.getDefaultProvider();
        String defModel = routing.getDefaultModel();
        if (defProvider != null && defModel != null) {
            Optional<LlmProviderAdapter> adapter = registry.find(defProvider);
            if (adapter.isPresent()) {
                log.debug("Router [default]: using {}/{}", defProvider, defModel);
                return new ProviderResolution(adapter.get(), adapter.get().providerId(), defModel);
            }
        }

        // ── Nothing matched ────────────────────────────────────────
        throw new LlmNoProviderFoundException(requestedProvider, requestedModel);
    }

    /**
     * Resolves one fallback-chain entry: an alias name or "provider/model". Returns empty (and logs)
     * for an unknown alias or a provider that is not registered. Does not probe availability.
     */
    public Optional<ProviderResolution> resolveTarget(String entry) {
        return resolveTarget(entry, Set.of());
    }

    /** As above; a model-group entry is picked among the deployments matching {@code tags} (empty: no filter). */
    public Optional<ProviderResolution> resolveTarget(String entry, Set<String> tags) {
        if (entry == null || entry.isBlank()) {
            return Optional.empty();
        }
        String target = entry.trim();
        Optional<ProviderResolution> group = deployments.pick(target, coolingDown, null, tags == null ? Set.of() : tags, Map.of());
        if (group.isPresent()) {
            return group;
        }
        if (!target.contains("/")) {
            String alias = findAlias(props.getRouting().effectiveAliases(), target);
            if (alias != null) {
                target = alias;
            } else {
                Optional<LlmProviderAdapter> byProvider = registry.find(target);
                if (byProvider.isPresent()) {
                    Optional<String> dm = defaultModelFor(target);
                    return dm.map(m -> new ProviderResolution(byProvider.get(), byProvider.get().providerId(), m));
                }
                log.warn("Router: fallback target '{}' is neither an alias nor provider/model — skipped", entry);
                return Optional.empty();
            }
        }
        if (!target.contains("/")) {
            return Optional.empty();
        }
        String[] parts = target.split("/", 2);
        String p = "google".equalsIgnoreCase(parts[0]) ? "googlegenai" : parts[0];
        return registry.find(p).map(a -> new ProviderResolution(a, a.providerId(), parts[1]));
    }

    /**
     * Startup validation of every configured chain entry (LiteLLM {@code refuse_malformed_fallbacks}).
     * Returns one message per problem: blank entry, unknown alias / provider. With
     * {@code strict-resolution=true} the caller may refuse to start.
     */
    public List<String> validateChains() {
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : fallbackChains.allEntries().entrySet()) {
            for (String entry : e.getValue()) {
                if (entry == null || entry.isBlank()) {
                    problems.add(e.getKey() + ": blank entry");
                } else if (resolveTarget(entry).isEmpty()) {
                    problems.add(e.getKey() + ": '" + entry + "' is not a known alias, provider or provider/model");
                }
            }
        }
        return problems;
    }

    /** Keys under which fallback chains are looked up for this request: as written, then resolved. */
    public List<String> lookupKeys(LlmChatRequest original, ProviderResolution resolution) {
        List<String> keys = new ArrayList<>();
        if (original.getModel() != null) {
            keys.add(original.getModel());
        }
        keys.add(resolution.describe());
        keys.add(resolution.resolvedModel());
        return keys;
    }

    private List<String> defaultChain() {
        return props.getRouting().getFallbacks() == null ? List.of() : props.getRouting().getFallbacks();
    }

    private static String findAlias(Map<String, String> aliases, String name) {
        if (name == null || aliases == null) {
            return null;
        }
        String t = aliases.get(name);
        if (t == null) {
            t = aliases.get(name.toLowerCase(Locale.ROOT));
        }
        return t;
    }

    /** Default model of a provider from {@code llmate.routing.provider-default-models} (built-in defaults live in the properties). */
    Optional<String> defaultModelFor(String provider) {
        if (provider == null) {
            return Optional.empty();
        }
        String p = provider.toLowerCase(Locale.ROOT);
        String configured = props.getRouting().getProviderDefaultModels().get(p);
        if (configured != null && !configured.isBlank()) {
            return Optional.of(configured);
        }
        return Optional.empty();
    }

    /** Status of every deployment of the group {@code r} was picked in, at this moment; empty for a plain target. */
    public List<Map<String, String>> candidatesOf(LlmChatRequest request, ProviderResolution r) {
        if (r.group() == null) {
            return List.of();
        }
        return deployments.candidates(r.group(), coolingDown, requestStrategy(request), effectiveTags(request)).stream()
                .map(c -> Map.of("key", c.key(), "status", c.status())).toList();
    }

    /** Name of the strategy that picks in the group of {@code r} (request override first); null for a plain target. */
    public String strategyNameOf(LlmChatRequest request, ProviderResolution r) {
        if (r.group() == null) {
            return null;
        }
        SelectionStrategy o = requestStrategy(request);
        return (o != null ? o : deployments.strategyOf(r.group())).toString();
    }

    /** Dry run: what the router would do for this request, without calling any provider. */
    public Map<String, Object> explain(LlmChatRequest request) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requested", Map.of(
                "provider", String.valueOf(request.getProvider()),
                "model", String.valueOf(request.getModel())));
        try {
            ProviderResolution r = resolve(request);
            out.put("resolved", r.describe());
            if (r.group() != null) {
                out.put("candidates", deployments.candidates(r.group(), coolingDown, requestStrategy(request),
                        effectiveTags(request)).stream()
                        .map(c -> Map.of("key", c.key(), "status", c.status())).toList());
            }
            List<String> keys = lookupKeys(request, r);
            out.put("lookupKeys", keys);
            Map<String, Object> chains = new LinkedHashMap<>();
            for (LlmFailureKind k : List.of(LlmFailureKind.INTERNAL_SERVER, LlmFailureKind.CONTEXT_WINDOW_EXCEEDED,
                    LlmFailureKind.CONTENT_POLICY)) {
                chains.put(k.configKey(), fallbackChains.chainFor(k, keys));
            }
            out.put("fallbackChains", chains);
            out.put("maxFallbacks", fallbackChains.maxFallbacks());
        } catch (RuntimeException e) {
            out.put("error", e.getMessage());
        }
        return out;
    }

    /**
     * Returns a list of available fallback resolutions defined in properties.
     */
    public List<ProviderResolution> resolveFallbacks() {
        List<ProviderResolution> resolutions = new ArrayList<>();
        for (String entry : props.getRouting().getFallbacks()) {
            if (entry == null || !entry.contains("/"))
                continue;
            String[] parts = entry.split("/", 2);
            String fbProvider = parts[0];
            String fbModel = parts[1];
            registry.find(fbProvider).ifPresent(adapter -> {
                if (usable(adapter, fbProvider + "/" + fbModel)) {
                    resolutions.add(new ProviderResolution(adapter, fbProvider, fbModel));
                }
            });
        }
        return resolutions;
    }

    /**
     * Whether a fallback-list candidate may be used. With background health checks the answer comes from the
     * stored result (no probe on the request path); otherwise the adapter is probed synchronously, as before.
     */
    private boolean usable(LlmProviderAdapter adapter, String key) {
        if (props.getRouting().getHealthCheck().isEnabled()) {
            return !coolingDown.test(key);
        }
        return adapter.isAvailable();
    }

    private String deduceProviderFromModel(String model) {
        String lowerModel = model.toLowerCase();
        if (lowerModel.contains("gpt") || lowerModel.contains("dall-e") || lowerModel.contains("tts")
                || lowerModel.contains("whisper") || lowerModel.contains("text-embedding")
                || lowerModel.contains("omni")) {
            return "openai";
        } else if (lowerModel.contains("claude")) {
            return "anthropic";
        } else if (lowerModel.contains("gemini")) {
            return "googlegenai";
        } else if (lowerModel.contains("mixtral") || lowerModel.contains("mistral")
                || lowerModel.contains("codestral")) {
            return "mistral";
        } else if (lowerModel.contains("deepseek")) {
            return "deepseek";
        } else if (lowerModel.contains("sonar")) {
            return "perplexity";
        } else if (lowerModel.contains("nemotron")) {
            return "nvidia";
        }
        return null;
    }
}
