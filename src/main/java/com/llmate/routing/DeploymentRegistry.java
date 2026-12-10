package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderClientFactory;
import com.llmate.provider.ProviderRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.*;
import java.util.function.DoubleSupplier;
import java.util.function.Predicate;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Model groups and their deployments, built once from {@code llmate.model-list}. Each deployment gets its own
 * adapter (own key / base URL), registered in the {@link ProviderRegistry} under the deployment id, so the rest
 * of the router (attempted set, cooldowns, headers, metrics) already works per deployment.
 *
 * <p>Selection is a weighted random pick (LiteLLM {@code simple-shuffle}); the other strategies are not ported.
 */
@Component
public class DeploymentRegistry {

    private static final Logger log = LoggerFactory.getLogger(DeploymentRegistry.class);

    /** group (lower case) to its deployments in config order. */
    /** Configured price per million tokens by deployment id (absent: unpriced). */
    private final Map<String, Double> costs = new java.util.concurrent.ConcurrentHashMap<>();
    /** Separate input / output price per million tokens by deployment id. */
    private final Map<String, double[]> prices = new java.util.concurrent.ConcurrentHashMap<>();
    /** Deployments that set only cache prices: {cacheRead, cacheWrite}, overlaid on the catalogue's base price. */
    private final Map<String, double[]> cacheOnlyPrices = new java.util.concurrent.ConcurrentHashMap<>();
    /** Per-deployment call timeout and first-chunk timeout by deployment id. */
    private final Map<String, Duration> timeouts = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Duration> streamTimeouts = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Duration> streamIdleTimeouts = new java.util.concurrent.ConcurrentHashMap<>();
    /** Deployments configured with {@code stream-usage=false}. */
    private final java.util.Set<String> noStreamUsage = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> numRetries = new java.util.concurrent.ConcurrentHashMap<>();
    /** itpm, otpm, rpd, tpd per deployment id (only deployments that set one). */
    private final Map<String, long[]> extraLimits = new java.util.concurrent.ConcurrentHashMap<>();
    private final Budgets budgets = new Budgets(System::currentTimeMillis);
    private final Map<String, Integer> maxOutputTokens = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Integer> maxInputTokens = new java.util.concurrent.ConcurrentHashMap<>();
    /** Deployment id to {vision, tools, json, audioInput, reasoning, videoInput} overrides of the catalogue flags (null entry = not overridden). */
    private final Map<String, Boolean[]> capabilityOverrides = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, String> modelInfoKeys = new java.util.concurrent.ConcurrentHashMap<>();
    /** Deployment id to the capabilities it serves, when {@code supported-endpoints} is configured. */
    private final Map<String, Set<com.llmate.model.LlmCapability>> endpoints = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Boolean> dropParams = new java.util.concurrent.ConcurrentHashMap<>();
    /** Deployment ids configured with {@code supports-assistant-prefill: false}. */
    private final Map<String, String> affinityHeaders = new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<String> noAssistantPrefill = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Deployment id (lower case) to {@code max-batch-size}. */
    private final Map<String, Integer> maxBatchSize = new java.util.concurrent.ConcurrentHashMap<>();
    /** Number of inputs of the embedding call being routed on this thread; null = not an embedding call. */
    private final ThreadLocal<Integer> batchSize = new ThreadLocal<>();
    /** Deployment id (lower case) to its configured {@code region}. */
    private final Map<String, String> regions = new java.util.concurrent.ConcurrentHashMap<>();
    /** The request's {@code allowed_model_region} on this thread; null = no region constraint. */
    private final ThreadLocal<String> allowedRegion = new ThreadLocal<>();

    /**
     * Runs {@code pick} with the request's allowed region (LiteLLM {@code allowed_model_region}): only deployments whose
     * region equals it are candidates. Null = no constraint.
     */
    public <T> T withAllowedRegion(String region, java.util.function.Supplier<T> pick) {
        String before = allowedRegion.get();
        if (region == null) {
            return pick.get();
        }
        allowedRegion.set(region);
        try {
            return pick.get();
        } finally {
            if (before == null) {
                allowedRegion.remove();
            } else {
                allowedRegion.set(before);
            }
        }
    }

    /**
     * Keeps the deployments of the request's allowed region. A deployment without a region is dropped; none left = no
     * deployment (no fallback to the whole group, as LiteLLM's region pre-call check).
     */
    private List<Entry> fitRegion(String group, List<Entry> all) {
        String want = allowedRegion.get();
        if (want == null) {
            return all;
        }
        List<Entry> inRegion = all.stream().filter(e -> want.equals(regions.get(e.deployment().id().toLowerCase(Locale.ROOT)))).toList();
        if (inRegion.isEmpty()) {
            throw new com.llmate.exception.LlmNoDeploymentException(group, "allowed_model_region", all.size());
        }
        return inRegion;
    }

    /** Runs {@code call} with the batch size known, so deployments with a {@code max-batch-size} below it are skipped. */
    public <T> T withBatchSize(int inputs, java.util.function.Supplier<T> call) {
        Integer before = batchSize.get();
        batchSize.set(inputs);
        try {
            return call.get();
        } finally {
            if (before == null) {
                batchSize.remove();
            } else {
                batchSize.set(before);
            }
        }
    }

    /**
     * The largest batch a single call of {@code group} can take when every deployment of it declares a
     * {@code max-batch-size} (the chunk size of a split batch); empty when one deployment has no limit.
     */
    public OptionalInt batchChunkOf(String group) {
        List<Entry> all = byGroup.get(group == null ? "" : group.toLowerCase(Locale.ROOT));
        if (all == null || all.isEmpty()) {
            return OptionalInt.empty();
        }
        int best = 0;
        for (Entry e : all) {
            Integer max = maxBatchSize.get(e.deployment().id().toLowerCase(Locale.ROOT));
            if (max == null) {
                return OptionalInt.empty();
            }
            best = Math.max(best, max);
        }
        return OptionalInt.of(best);
    }

    /** Keeps the deployments whose {@code max-batch-size} fits the batch on this thread; none fitting = no provider. */
    private List<Entry> fitBatch(String group, List<Entry> pool) {
        Integer n = batchSize.get();
        if (n == null || maxBatchSize.isEmpty()) {
            return pool;
        }
        List<Entry> fit = pool.stream().filter(e -> {
            Integer max = maxBatchSize.get(e.deployment().id().toLowerCase(Locale.ROOT));
            return max == null || n <= max;
        }).toList();
        if (fit.isEmpty()) {
            throw new com.llmate.exception.LlmNoProviderFoundException(null, group);
        }
        return fit;
    }
    /** Deployment ids configured with {@code supports-assistant-prefill: true} (overrides the catalogue). */
    private final Set<String> yesAssistantPrefill = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Set<String> noHealthCheck = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile Map<String, List<Entry>> byGroup = new LinkedHashMap<>();
    /** User-declared wildcard entries ({@code name: "openai/*"}), most specific first. */
    private final List<LlmateProperties.ModelEntry> patterns = new ArrayList<>();
    private final Map<String, ProviderClientFactory> byType = new HashMap<>();
    private final Set<String> ids = new HashSet<>();
    private final Map<String, Integer> perGroup = new HashMap<>();
    private final ProviderRegistry providers;
    /** Upper bound of groups created on demand from patterns (a client could send any model name). */
    private static final int MAX_DYNAMIC_GROUPS = 500;
    private int dynamicGroups;
    /** Told each deployment of a group created on demand (implicit or pattern), so the gateway can set its cooldown and solo rule. */
    private java.util.function.Consumer<Deployment> dynamicListener = d -> { };
    private final DoubleSupplier random;
    private final SelectionStrategy strategy;
    /** Deployment id to its {@code tag-regex} patterns (only the deployments that have some). */
    private final Map<String, List<java.util.regex.Pattern>> tagPatterns = new HashMap<>();
    /** Lower-case groups with {@code enable-tag-filtering: false}: requests ignore their tags. */
    private final Set<String> tagFilterOff = new java.util.HashSet<>();
    /** Lower-case groups with an {@code allow-fail-open} deployment: no tag match falls to the untagged deployments. */
    private final Set<String> failOpenGroups = new java.util.HashSet<>();
    private final String customName;
    private final Map<String, String> groupCustomNames = new HashMap<>();
    private volatile Map<String, DeploymentSelector> selectors = Map.of();

    /** Spring injects every {@link DeploymentSelector} bean by bean name (none is required). */
    @Autowired(required = false)
    public void setSelectors(Map<String, DeploymentSelector> selectors) {
        this.selectors = selectors == null ? Map.of() : Map.copyOf(selectors);
    }

    /** The selector bean of a group's {@code custom:<name>} strategy; fails when it is configured but absent. */
    private DeploymentSelector selectorOf(String group) {
        String name = groupCustomNames.getOrDefault(group == null ? "" : group.toLowerCase(Locale.ROOT), customName);
        if (name == null) {
            return null;
        }
        DeploymentSelector s = selectors.get(name);
        if (s == null) {
            throw new IllegalStateException("llmate.routing.strategy: no DeploymentSelector bean named '" + name + "'");
        }
        return s;
    }
    /** group (lower case) to its own strategy; groups not listed use {@link #strategy}. */
    private final Map<String, SelectionStrategy> groupStrategies = new HashMap<>();
    /** Per-deployment counters on the registry clock, so tests can run the windows on a fake time. */
    private final DeploymentStats stats = new DeploymentStats(() -> this.clock.getAsLong());
    /** One wildcard deployment ({@code provider/*}) per provider enabled through {@code llmate.providers.*}. */
    private final List<Deployment> implicit = new ArrayList<>();

    /** (group + session) to the pinned deployment key and its expiry in epoch ms. */
    private final Map<String, Object[]> pins = new java.util.concurrent.ConcurrentHashMap<>();
    java.util.function.LongSupplier clock = System::currentTimeMillis;
    private final ModelCatalog catalog;
    private final boolean affinityEnabled;
    private final double latencyBuffer;
    private final boolean endpointsFromCatalog;
    private final boolean weightedFailover;
    private final long affinityTtlMs;
    private final boolean promptCacheAffinity;
    private final boolean tenantAffinity;
    private final long promptCacheTtlMs;

    record Entry(Deployment deployment, ProviderResolution resolution) { }

    @Autowired
    public DeploymentRegistry(LlmateProperties props, ProviderRegistry providers, List<ProviderClientFactory> factories) {
        this(props, providers, factories, () -> ThreadLocalRandom.current().nextDouble());
    }

    public DeploymentRegistry(LlmateProperties props, ProviderRegistry providers, List<ProviderClientFactory> factories,
                              DoubleSupplier random) {
        this.random = random;
        ModelCatalog loaded = ModelCatalog.load(props.getRouting().isModelCatalogEnabled(), props.getRouting().getModelCatalogFile());
        // a refreshed catalogue is private to this registry; the bundled one is shared
        this.catalog = props.getRouting().getModelCatalogUrl() == null ? loaded : loaded.copy();
        this.affinityEnabled = props.getRouting().isAffinityEnabled();
        this.promptCacheAffinity = props.getRouting().isPromptCacheAffinity();
        this.tenantAffinity = props.getRouting().isTenantAffinity();
        this.promptCacheTtlMs = props.getRouting().getPromptCacheTtl() == null ? 0 : props.getRouting().getPromptCacheTtl().toMillis();
        this.affinityTtlMs = props.getRouting().getAffinityTtl() == null ? 0 : props.getRouting().getAffinityTtl().toMillis();
        props.getRouting().getAffinityGroups().forEach((g, kinds) ->
                affinityKinds.put(g.toLowerCase(Locale.ROOT), parseAffinityKinds(g, kinds)));
        this.strategy = SelectionStrategy.parse(props.getRouting().getStrategy());
        this.customName = SelectionStrategy.customName(props.getRouting().getStrategy());
        Double lb = props.getRouting().getStrategyArgs().get("latency-buffer");
        if (lb != null && lb < 0) {
            throw new IllegalStateException("llmate.routing.strategy-args.latency-buffer must be >= 0");
        }
        this.latencyBuffer = lb == null ? 0 : lb;
        Double ttl = props.getRouting().getStrategyArgs().get("ttl");
        if (ttl != null && ttl < 0) {
            throw new IllegalStateException("llmate.routing.strategy-args.ttl must be >= 0");
        }
        stats.setLatencyTtl(ttl == null ? null : java.time.Duration.ofMillis((long) (ttl * 1000)));
        Double maxSamples = props.getRouting().getStrategyArgs().get("max-samples");
        if (maxSamples != null && (maxSamples < 1 || maxSamples != Math.floor(maxSamples))) {
            throw new IllegalStateException("llmate.routing.strategy-args.max-samples must be a whole number >= 1");
        }
        stats.setMaxSamples(maxSamples == null ? 0 : maxSamples.intValue());
        this.endpointsFromCatalog = props.getRouting().isEndpointsFromCatalog();
        this.weightedFailover = props.getRouting().isWeightedFailover();
        props.getRouting().getGroupStrategy().forEach((g, v) ->
                {
                    groupStrategies.put(g.toLowerCase(Locale.ROOT), SelectionStrategy.parse(v));
                    if (SelectionStrategy.customName(v) != null) {
                        groupCustomNames.put(g.toLowerCase(Locale.ROOT), SelectionStrategy.customName(v));
                    }
                });
        try {
            stats.setDailyResetOffset(Duration.between(java.time.LocalTime.MIDNIGHT,
                    java.time.LocalTime.parse(props.getRouting().getDailyResetTime())));
        } catch (java.time.format.DateTimeParseException ex) {
            throw new IllegalStateException("llmate.routing.daily-reset-time must be HH:mm, got '"
                    + props.getRouting().getDailyResetTime() + "'");
        }
        props.getRouting().getBudgets().forEach((p, b) -> {
            if (!(b.getLimit() > 0) || b.getPeriod() == null || b.getPeriod().isZero() || b.getPeriod().isNegative()) {
                throw new IllegalStateException("llmate.routing.budgets." + p + ": 'limit' and 'period' must be > 0");
            }
            budgets.set("provider:" + p, new Budgets.Limit(b.getLimit(), b.getPeriod()));
        });
        for (var kind : List.of(Map.entry("tag", props.getRouting().getTagBudgets()), Map.entry("tenant", props.getRouting().getTenantBudgets()))) {
            kind.getValue().forEach((n, b) -> {
                if (!(b.getLimit() > 0) || b.getPeriod() == null || b.getPeriod().isZero() || b.getPeriod().isNegative()) {
                    throw new IllegalStateException("llmate.routing." + kind.getKey() + "-budgets." + n + ": 'limit' and 'period' must be > 0");
                }
                budgets.set(kind.getKey() + ":" + n, new Budgets.Limit(b.getLimit(), b.getPeriod()));
            });
        }
        providers.all().stream().map(LlmProviderAdapter::providerId)
                .sorted().forEach(id -> implicit.add(Deployment.wildcard(id.toLowerCase(Locale.ROOT))));
        this.providers = providers;
        factories.forEach(f -> byType.put(f.providerType(), f));
        int index = 0;
        for (LlmateProperties.ModelEntry e : props.getModelList()) {
            index++;
            String where = "llmate.model-list[" + (index - 1) + "]";
            try {
            applyCredential(e, props.getCredentials(), where);
            if (isPattern(e)) {
                addPattern(e, where);
            } else {
                registerEntry(e, where, byGroup);
            }
            } catch (IllegalStateException | IllegalArgumentException ex) {
                if (!props.getRouting().isIgnoreInvalidDeployments()) {
                    throw ex;
                }
                log.warn("LLMate: ignoring invalid deployment, {}", ex.getMessage());
            }
        }
        checkCrossGroupCollisions(props.getRouting().isCrossGroupCollisionCheck());
        buildRoutingGroups(props.getRouting().getRoutingGroups());
    }

    /** Fills the entry's missing {@code api-key} / {@code base-url} from its named credential block. */
    private static void applyCredential(LlmateProperties.ModelEntry e, Map<String, LlmateProperties.Credential> all, String where) {
        String name = e.getCredentialName();
        if (name == null || name.isBlank()) {
            return;
        }
        LlmateProperties.Credential c = all.get(name.trim());
        if (c == null) {
            throw new IllegalStateException(where + ": unknown 'credential-name' '" + name + "', known: " + new TreeSet<>(all.keySet()));
        }
        if ((e.getApiKey() == null || e.getApiKey().isBlank()) && c.getApiKey() != null) {
            e.setApiKey(c.getApiKey());
        }
        if ((e.getBaseUrl() == null || e.getBaseUrl().isBlank()) && c.getBaseUrl() != null) {
            e.setBaseUrl(c.getBaseUrl());
        }
    }

    /** Same upstream in two groups with different limits: each group counts its own usage, so the limits are not shared. */
    private void checkCrossGroupCollisions(boolean fail) {
        Map<String, Deployment> seen = new HashMap<>();
        for (List<Entry> l : byGroup.values()) {
            for (Entry e : l) {
                Deployment d = e.deployment();
                String up = d.providerType() + "|" + d.baseUrl() + "|" + d.model() + "|" + d.apiKey();
                Deployment o = seen.putIfAbsent(up, d);
                if (o != null && !o.group().equalsIgnoreCase(d.group())
                        && (o.rpm() != d.rpm() || o.tpm() != d.tpm() || o.maxParallelRequests() != d.maxParallelRequests())) {
                    String msg = "upstream " + d.providerType() + " " + d.baseUrl() + " " + d.model() + " is declared in groups '"
                            + o.group() + "' and '" + d.group() + "' with different rpm / tpm / max-parallel-requests";
                    if (fail) {
                        throw new IllegalStateException(msg);
                    }
                    log.warn("LLMate: {}", msg);
                }
            }
        }
    }

    /** Adds each routing group as a group holding the deployments of its member groups (order = priority when asked). */
    private void buildRoutingGroups(List<LlmateProperties.RoutingConfig.RoutingGroup> defs) {
        if (defs.isEmpty()) {
            return;
        }
        Map<String, List<Entry>> copy = new LinkedHashMap<>(byGroup);
        for (var rg : defs) {
            String name = rg.getName() == null ? "" : rg.getName().trim();
            String key = name.toLowerCase(Locale.ROOT);
            if (name.isEmpty() || rg.getMembers().isEmpty()) {
                throw new IllegalStateException("llmate.routing.routing-groups: 'name' and 'members' are required");
            }
            if (copy.containsKey(key) || providers.contains(key)) {
                throw new IllegalStateException("routing group '" + name + "' clashes with an existing group or provider");
            }
            List<Entry> union = new ArrayList<>();
            Map<String, Integer> explicit = new HashMap<>();
            rg.getMemberPriorities().forEach((m, p) -> explicit.put(m == null ? "" : m.trim().toLowerCase(Locale.ROOT), p));
            for (var ep : explicit.entrySet()) {
                if (!rg.getMembers().stream().anyMatch(m -> m != null && m.trim().equalsIgnoreCase(ep.getKey()))) {
                    throw new IllegalStateException("routing group '" + name + "': member-priorities names '" + ep.getKey()
                            + "', which is not a member");
                }
                if (ep.getValue() == null || ep.getValue() < 1) {
                    throw new IllegalStateException("routing group '" + name + "': member-priorities of '" + ep.getKey()
                            + "' must be a whole number >= 1");
                }
            }
            int priority = 0;
            for (String m : rg.getMembers()) {
                priority++;
                String memberKey = m == null ? "" : m.trim().toLowerCase(Locale.ROOT);
                List<Entry> members = byGroup.get(memberKey);
                if (members == null) {
                    throw new IllegalStateException("routing group '" + name + "': unknown member group '" + m + "'");
                }
                for (Entry e : members) {
                    Deployment d = e.deployment();
                    if (explicit.containsKey(memberKey)) {
                        d = d.toBuilder().order(explicit.get(memberKey)).build();
                    } else if (rg.isPriorityMode()) {
                        d = d.toBuilder().order(priority).build();
                    }
                    var r = e.resolution();
                    union.add(new Entry(d, new ProviderResolution(r.adapter(), r.resolvedProvider(), r.resolvedModel(), name)));
                }
            }
            copy.put(key, union);
        }
        byGroup = copy;
    }

    /** Refuses a configured number that is NaN, infinite or negative, naming the entry and the field. */
    static void requireFiniteNonNegative(String where, String field, Double v) {
        if (v != null && (Double.isNaN(v) || Double.isInfinite(v) || v < 0)) {
            throw new IllegalStateException(where + ": '" + field + "' must be a finite number >= 0, got " + v);
        }
    }

    /** Validates one model-list entry and registers its deployment (and adapter) into {@code target}. */
    private void registerEntry(LlmateProperties.ModelEntry e, String where, Map<String, List<Entry>> target) {
        if (e.getName() == null || e.getName().isBlank() || e.getModel() == null || e.getModel().isBlank()) {
            throw new IllegalStateException(where + ": 'name' and 'model' are required");
        }
        ProviderClientFactory f = byType.get(e.getProvider() == null ? "" : e.getProvider().toLowerCase(Locale.ROOT));
        if (f == null) {
            throw new IllegalStateException(where + ": unsupported provider '" + e.getProvider()
                    + "', supported: " + new TreeSet<>(byType.keySet()));
        }
        if (e.getBaseUrl() == null || e.getBaseUrl().isBlank()) {
            throw new IllegalStateException(where + ": 'base-url' is required");
        }
        if (e.getWeight() != null && (!(e.getWeight() > 0) || Double.isInfinite(e.getWeight()))) {
            throw new IllegalStateException(where + ": 'weight' must be a finite number > 0");
        }
        // NaN and infinite prices or budgets would pass the > / < checks below and corrupt every cost (LiteLLM deployment_numbers)
        requireFiniteNonNegative(where, "max-budget", e.getMaxBudget());
        requireFiniteNonNegative(where, "cost-per-million-tokens", e.getCostPerMillionTokens());
        requireFiniteNonNegative(where, "input-cost-per-million", e.getInputCostPerMillion());
        requireFiniteNonNegative(where, "output-cost-per-million", e.getOutputCostPerMillion());
        requireFiniteNonNegative(where, "cache-read-cost-per-million", e.getCacheReadCostPerMillion());
        requireFiniteNonNegative(where, "cache-write-cost-per-million", e.getCacheWriteCostPerMillion());
        String group = e.getName().trim();
        int n = perGroup.merge(group.toLowerCase(Locale.ROOT), 1, Integer::sum);
        String id = (e.getId() != null && !e.getId().isBlank() ? e.getId().trim() : group + "-" + n)
                .toLowerCase(Locale.ROOT);
        if (!ids.add(id) || providers.contains(id)) {
            throw new IllegalStateException(where + ": deployment id '" + id + "' is already used");
        }
        if (e.getOrder() < 1) {
            throw new IllegalStateException(where + ": 'order' must be >= 1");
        }
        if (e.getMaxParallelRequests() < 0) {
            throw new IllegalStateException(where + ": 'max-parallel-requests' must be >= 0");
        }
        if (e.getRpm() < 0 || e.getTpm() < 0) {
            throw new IllegalStateException(where + ": 'rpm' and 'tpm' must be >= 0");
        }
        if (e.getCooldownTime() != null && (e.getCooldownTime().isNegative() || e.getCooldownTime().isZero())) {
            throw new IllegalStateException(where + ": 'cooldown-time' must be > 0");
        }
        Deployment d = Deployment.builder(id, group, f.providerType(), e.getModel().trim())
                .apiKey(e.getApiKey()).baseUrl(e.getBaseUrl().trim()).weight(effectiveWeight(e)).order(e.getOrder())
                .maxParallelRequests(e.getMaxParallelRequests()).rpm(e.getRpm()).tpm(e.getTpm())
                .cooldownTime(e.getCooldownTime())
                .tags(e.getTags().stream().filter(t -> t != null && !t.isBlank())
                        .map(t -> t.trim().toLowerCase(Locale.ROOT)).collect(java.util.stream.Collectors.toSet()))
                .options(providerOptions(e))
                .build();
        java.time.Duration hardLimit = e.getTimeout() != null && !e.getTimeout().isNegative() && !e.getTimeout().isZero()
                ? e.getTimeout() : null;
        List<java.util.regex.Pattern> patterns = new ArrayList<>();
        for (String rx : e.getTagRegex()) {
            try {
                patterns.add(java.util.regex.Pattern.compile(rx.trim(), java.util.regex.Pattern.CASE_INSENSITIVE));
            } catch (java.util.regex.PatternSyntaxException ex) {
                throw new IllegalStateException(where + ": invalid 'tag-regex' '" + rx + "': " + ex.getDescription(), ex);
            }
        }
        if (!patterns.isEmpty()) {
            tagPatterns.put(id, List.copyOf(patterns));
        }
        // group-level tag settings are read from every deployment of the group, healthy or not
        if (Boolean.FALSE.equals(e.getEnableTagFiltering())) {
            tagFilterOff.add(groupKey(group));
        }
        if (e.isAllowFailOpen()) {
            failOpenGroups.add(groupKey(group));
        }
        LlmProviderAdapter adapter = f.create(d, hardLimit);
        providers.register(adapter);
        target.computeIfAbsent(group.toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                .add(new Entry(d, new ProviderResolution(adapter, id, d.model(), group)));
        if (e.getCostPerMillionTokens() != null) {
            if (e.getCostPerMillionTokens() < 0) {
                throw new IllegalStateException(where + ": 'cost-per-million-tokens' must be >= 0");
            }
            costs.put(id, e.getCostPerMillionTokens());
        }
        if (e.getInputCostPerMillion() == null && e.getOutputCostPerMillion() == null
                && (e.getCacheReadCostPerMillion() != null || e.getCacheWriteCostPerMillion() != null)) {
            Double cr = e.getCacheReadCostPerMillion();
            Double cw = e.getCacheWriteCostPerMillion();
            if ((cr != null && cr < 0) || (cw != null && cw < 0)) {
                throw new IllegalStateException(where + ": 'cache-read-cost-per-million' and 'cache-write-cost-per-million' must be >= 0");
            }
            cacheOnlyPrices.put(id, new double[] {cr == null ? Double.NaN : cr, cw == null ? Double.NaN : cw});
        }
        if (e.getInputCostPerMillion() != null || e.getOutputCostPerMillion() != null) {
            double in = e.getInputCostPerMillion() == null ? 0 : e.getInputCostPerMillion();
            double out = e.getOutputCostPerMillion() == null ? 0 : e.getOutputCostPerMillion();
            if (in < 0 || out < 0) {
                throw new IllegalStateException(where + ": 'input-cost-per-million' and 'output-cost-per-million' must be >= 0");
            }
            Double cr = e.getCacheReadCostPerMillion();
            Double cw = e.getCacheWriteCostPerMillion();
            if ((cr != null && cr < 0) || (cw != null && cw < 0)) {
                throw new IllegalStateException(where + ": 'cache-read-cost-per-million' and 'cache-write-cost-per-million' must be >= 0");
            }
            prices.put(id, new double[] {in, out, cr == null ? Double.NaN : cr, cw == null ? Double.NaN : cw});
        }
        if (e.getTimeout() != null) {
            if (e.getTimeout().isNegative() || e.getTimeout().isZero()) {
                throw new IllegalStateException(where + ": 'timeout' must be > 0");
            }
            timeouts.put(id, e.getTimeout());
        }
        if (e.getStreamTimeout() != null) {
            if (e.getStreamTimeout().isNegative() || e.getStreamTimeout().isZero()) {
                throw new IllegalStateException(where + ": 'stream-timeout' must be > 0");
            }
            streamTimeouts.put(id, e.getStreamTimeout());
        }
        if (e.getStreamIdleTimeout() != null) {
            if (e.getStreamIdleTimeout().isNegative() || e.getStreamIdleTimeout().isZero()) {
                throw new IllegalStateException(where + ": 'stream-idle-timeout' must be > 0");
            }
            streamIdleTimeouts.put(id, e.getStreamIdleTimeout());
        }
        if (e.getNumRetries() != null) {
            if (e.getNumRetries() < 0) {
                throw new IllegalStateException(where + ": 'num-retries' must be >= 0");
            }
            numRetries.put(id, e.getNumRetries());
        }
        if (Boolean.FALSE.equals(e.getStreamUsage())) {
            noStreamUsage.add(id);
        }
        if (e.getMaxInputTokens() != null) {
            if (e.getMaxInputTokens() <= 0) {
                throw new IllegalStateException(where + ": 'max-input-tokens' must be > 0");
            }
            maxInputTokens.put(id, e.getMaxInputTokens());
        }
        if (e.getItpm() < 0 || e.getOtpm() < 0 || e.getRpd() < 0 || e.getTpd() < 0) {
            throw new IllegalStateException(where + ": 'itpm', 'otpm', 'rpd' and 'tpd' must be >= 0");
        }
        if (e.getItpm() > 0 || e.getOtpm() > 0 || e.getRpd() > 0 || e.getTpd() > 0) {
            extraLimits.put(id, new long[] {e.getItpm(), e.getOtpm(), e.getRpd(), e.getTpd()});
            if (e.getRpd() > 0 || e.getTpd() > 0) {
                stats.trackDaily(id + "/" + e.getModel().trim());
            }
        }
        if (e.getMaxBudget() != null) {
            if (!(e.getMaxBudget() > 0) || e.getBudgetDuration() == null || e.getBudgetDuration().isZero()
                    || e.getBudgetDuration().isNegative()) {
                throw new IllegalStateException(where + ": 'max-budget' and 'budget-duration' must both be set and > 0");
            }
            budgets.set("deployment:" + id, new Budgets.Limit(e.getMaxBudget(), e.getBudgetDuration()));
        }
        if (e.getMaxOutputTokens() != null) {
            if (e.getMaxOutputTokens() <= 0) {
                throw new IllegalStateException(where + ": 'max-output-tokens' must be > 0");
            }
            maxOutputTokens.put(id, e.getMaxOutputTokens());
        }
        if (e.getSupportsVision() != null || e.getSupportsTools() != null || e.getSupportsJson() != null
                || e.getSupportsAudioInput() != null || e.getSupportsReasoning() != null || e.getSupportsVideoInput() != null) {
            capabilityOverrides.put(id, new Boolean[] {e.getSupportsVision(), e.getSupportsTools(), e.getSupportsJson(),
                    e.getSupportsAudioInput(), e.getSupportsReasoning(), e.getSupportsVideoInput()});
        }
        if (e.getModelInfoKey() != null && !e.getModelInfoKey().isBlank()) {
            if (catalog.find(null, e.getModelInfoKey()).isEmpty()) {
                throw new IllegalStateException(where + ": 'model-info-key' '" + e.getModelInfoKey()
                        + "' is not in the model catalogue");
            }
            modelInfoKeys.put(id, e.getModelInfoKey());
        }
        if (!e.getSupportedEndpoints().isEmpty()) {
            endpoints.put(id, parseEndpoints(e.getSupportedEndpoints(), where));
        } else if (endpointsFromCatalog) {
            String key = modelInfoKeys.get(id);
            catalog.find(key != null ? null : f.providerType(), key != null ? key : d.model()).map(ModelCatalog.Info::mode)
                    .filter(m -> "chat".equals(m) || "embedding".equals(m))
                    .ifPresent(m -> endpoints.put(id, parseEndpoints(Set.of(m), where)));
        }
        if (e.getDropParams() != null) {
            dropParams.put(id, e.getDropParams());
        }
        if (e.getMaxBatchSize() != null) {
            if (e.getMaxBatchSize() < 1) {
                throw new IllegalStateException(where + ": 'max-batch-size' must be > 0");
            }
            maxBatchSize.put(id.toLowerCase(Locale.ROOT), e.getMaxBatchSize());
        }
        if (e.getRegion() != null && !e.getRegion().isBlank()) {
            regions.put(id.toLowerCase(Locale.ROOT), e.getRegion().trim());
        }
        if (e.getProviderAffinityHeader() != null && !e.getProviderAffinityHeader().isBlank()) {
            affinityHeaders.put(id.toLowerCase(Locale.ROOT), e.getProviderAffinityHeader().trim());
        }
        if (Boolean.FALSE.equals(e.getSupportsAssistantPrefill())) {
            noAssistantPrefill.add(id.toLowerCase(Locale.ROOT));
        } else if (Boolean.TRUE.equals(e.getSupportsAssistantPrefill())) {
            yesAssistantPrefill.add(id.toLowerCase(Locale.ROOT));
        }
        if (Boolean.FALSE.equals(e.getHealthCheck())) {
            noHealthCheck.add(id);
        }
        log.info("LLMate deployment {}", d);
    }

    private static Set<com.llmate.model.LlmCapability> parseEndpoints(Set<String> names, String where) {
        Set<com.llmate.model.LlmCapability> out = java.util.EnumSet.noneOf(com.llmate.model.LlmCapability.class);
        for (String n : names) {
            switch (n.trim().toLowerCase(Locale.ROOT)) {
                case "chat" -> { out.add(com.llmate.model.LlmCapability.CHAT); out.add(com.llmate.model.LlmCapability.STREAMING); }
                case "embeddings", "embedding" -> out.add(com.llmate.model.LlmCapability.EMBEDDINGS);
                case "image", "images", "image-generation" -> out.add(com.llmate.model.LlmCapability.IMAGE_GENERATION);
                case "transcription", "audio-transcription" -> out.add(com.llmate.model.LlmCapability.AUDIO_TRANSCRIPTION);
                case "tts", "speech", "audio-tts" -> out.add(com.llmate.model.LlmCapability.AUDIO_TTS);
                case "moderation", "moderations" -> out.add(com.llmate.model.LlmCapability.MODERATION);
                default -> throw new IllegalStateException(where + ": unknown 'supported-endpoints' value '" + n + "'");
            }
        }
        return out;
    }

    /** False when the deployment lists {@code supported-endpoints} that exclude {@code cap}. */
    public boolean serves(String deploymentId, com.llmate.model.LlmCapability cap) {
        Set<com.llmate.model.LlmCapability> s = deploymentId == null ? null : endpoints.get(deploymentId.toLowerCase(Locale.ROOT));
        return s == null || s.contains(cap);
    }

    /** The deployment's own {@code drop-params}, or null when unset (router default applies). */
    public Boolean dropParamsOf(String id) {
        return id == null ? null : dropParams.get(id.toLowerCase(Locale.ROOT));
    }

    /** The deployment's {@code provider-affinity-header} name, or null. */
    public String affinityHeaderOf(String deploymentId) {
        return deploymentId == null ? null : affinityHeaders.get(deploymentId.toLowerCase(Locale.ROOT));
    }

    /**
     * May the target take an assistant prefix (a partial answer continued as an assistant turn)? The deployment's
     * {@code supports-assistant-prefill} wins when set; otherwise the catalogue's flag (LiteLLM
     * {@code supports_assistant_prefill}); unset everywhere = allowed. Other targets (provider ids) are allowed.
     */
    public boolean canTakeAssistantPrefill(String deploymentId) {
        if (deploymentId == null) {
            return true;
        }
        String k = deploymentId.toLowerCase(Locale.ROOT);
        if (noAssistantPrefill.contains(k)) {
            return false;
        }
        if (yesAssistantPrefill.contains(k)) {
            return true;
        }
        return byId(deploymentId).map(ProviderResolution::describe).map(this::deploymentOf)
                .flatMap(this::info).map(ModelCatalog.Info::assistantPrefill)
                .map(Boolean.FALSE::equals).map(refused -> !refused).orElse(true);
    }

    /** True for a deployment configured with {@code health-check: false}. */
    public boolean healthCheckDisabled(String id) {
        return id != null && noHealthCheck.contains(id.toLowerCase(Locale.ROOT));
    }

    /** No deployments (plain provider-based routing only). */
    public static DeploymentRegistry empty() {
        return new DeploymentRegistry(new LlmateProperties(), new ProviderRegistry(List.of()), List.of());
    }

    /** Implicit {@code provider/*} deployments: what the shorthand {@code provider/model} routes to (read-only view). */
    public List<Deployment> implicitDeployments() {
        return Collections.unmodifiableList(implicit);
    }

    /** The exact deployment with this id (case-insensitive), bypassing selection. */
    public Optional<ProviderResolution> byId(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return byGroup.values().stream().flatMap(List::stream)
                .filter(e -> e.deployment().id().equalsIgnoreCase(id.trim()))
                .map(Entry::resolution).findFirst();
    }

    public boolean isGroup(String name) {
        if (name == null) {
            return false;
        }
        return byGroup.containsKey(name.toLowerCase(Locale.ROOT)) || materialize(name);
    }

    // ---- user-declared wildcard deployments (LiteLLM PatternMatchRouter) ----

    private static boolean isPattern(LlmateProperties.ModelEntry e) {
        return e.getName() != null && e.getName().indexOf('*') >= 0;
    }

    private void addPattern(LlmateProperties.ModelEntry e, String where) {
        String name = e.getName().trim();
        if (name.indexOf('*') != name.lastIndexOf('*')) {
            throw new IllegalStateException(where + ": a pattern 'name' may contain only one '*'");
        }
        if (e.getModel() == null || e.getModel().isBlank()) {
            throw new IllegalStateException(where + ": 'name' and 'model' are required");
        }
        if (e.getModel().indexOf('*') != e.getModel().lastIndexOf('*')) {
            throw new IllegalStateException(where + ": 'model' may contain only one '*'");
        }
        if (!byType.containsKey(e.getProvider() == null ? "" : e.getProvider().toLowerCase(Locale.ROOT))) {
            throw new IllegalStateException(where + ": unsupported provider '" + e.getProvider()
                    + "', supported: " + new TreeSet<>(byType.keySet()));
        }
        if (e.getBaseUrl() == null || e.getBaseUrl().isBlank()) {
            throw new IllegalStateException(where + ": 'base-url' is required");
        }
        patterns.add(e);
        patterns.sort(java.util.Comparator.comparingInt((LlmateProperties.ModelEntry x) -> x.getName().trim().length()).reversed());
        log.info("LLMate wildcard deployment pattern '{}' -> model '{}'", name, e.getModel());
    }

    /** The part of {@code name} matched by the {@code *} of {@code pattern}, or null when it does not match. */
    static String capture(String pattern, String name) {
        int star = pattern.indexOf('*');
        String pre = pattern.substring(0, star).toLowerCase(Locale.ROOT);
        String suf = pattern.substring(star + 1).toLowerCase(Locale.ROOT);
        String lower = name.toLowerCase(Locale.ROOT);
        if (name.length() < pre.length() + suf.length() || !lower.startsWith(pre) || !lower.endsWith(suf)) {
            return null;
        }
        return name.substring(pre.length(), name.length() - suf.length());
    }

    /** Registers the listener called for every deployment of a group created on demand (replaces the previous one). */
    public synchronized void onDynamicDeployment(java.util.function.Consumer<Deployment> listener) {
        this.dynamicListener = listener == null ? d -> { } : listener;
    }

    private void announceDynamic(String key) {
        deployments(key).forEach(dynamicListener);
    }

    /** Creates, on first use, the group {@code name} from the most specific matching pattern; false when none matches. */
    private synchronized boolean materialize(String name) {
        if (patterns.isEmpty() || name.isBlank()) {
            return false;
        }
        String key = name.toLowerCase(Locale.ROOT);
        if (byGroup.containsKey(key)) {
            return true;
        }
        if (dynamicGroups >= MAX_DYNAMIC_GROUPS) {
            return false;
        }
        for (LlmateProperties.ModelEntry pat : patterns) {
            String cap = capture(pat.getName().trim(), name.trim());
            if (cap == null) {
                continue;
            }
            String oldName = pat.getName();
            String oldId = pat.getId();
            String oldModel = pat.getModel();
            try {
                pat.setName(name.trim());
                pat.setId(name.trim().replace('/', '_').toLowerCase(Locale.ROOT) + "-1");
                pat.setModel(oldModel.indexOf('*') >= 0 ? oldModel.replace("*", cap) : oldModel);
                Map<String, List<Entry>> copy = new LinkedHashMap<>(byGroup);
                registerEntry(pat, "pattern '" + oldName + "'", copy);
                byGroup = copy;
                dynamicGroups++;
                announceDynamic(key);
                return true;
            } catch (IllegalStateException | IllegalArgumentException ex) {
                log.warn("LLMate: pattern '{}' could not serve '{}': {}", oldName, name, ex.getMessage());
                return false;
            } finally {
                pat.setName(oldName);
                pat.setId(oldId);
                pat.setModel(oldModel);
            }
        }
        return false;
    }

    /**
     * Creates, on first use, the one-deployment group {@code provider/model} around the already configured adapter of
     * {@code provider} (LiteLLM's implicit {@code provider/*} deployment). Its stats / cooldown key is the same
     * {@code provider/model} as the plain route had. False when the provider is not registered, the name already is a
     * group, or the cap of dynamic groups is reached.
     */
    public synchronized boolean materializeImplicit(String shorthand) {
        if (shorthand == null || shorthand.indexOf('/') <= 0 || shorthand.endsWith("/")) {
            return false;
        }
        String key = shorthand.toLowerCase(Locale.ROOT);
        if (byGroup.containsKey(key)) {
            return true;
        }
        if (dynamicGroups >= MAX_DYNAMIC_GROUPS) {
            return false;
        }
        String provider = key.substring(0, key.indexOf('/'));
        String model = shorthand.substring(shorthand.indexOf('/') + 1);
        Optional<LlmProviderAdapter> adapter = providers.find(provider);
        if (adapter.isEmpty() || !ids.add(key)) {
            return false;
        }
        Deployment d = Deployment.builder(key, key, adapter.get().providerId(), model).build();
        Map<String, List<Entry>> copy = new LinkedHashMap<>(byGroup);
        copy.put(key, List.of(new Entry(d, new ProviderResolution(adapter.get(), adapter.get().providerId(), model, key))));
        byGroup = copy;
        dynamicGroups++;
        announceDynamic(key);
        return true;
    }

    public Set<String> groups() {
        return Collections.unmodifiableSet(byGroup.keySet());
    }

    public List<Deployment> deployments(String group) {
        return byGroup.getOrDefault(group == null ? "" : group.toLowerCase(Locale.ROOT), List.of()).stream()
                .map(Entry::deployment).toList();
    }

    /**
     * Weighted random pick (saturated deployments, see {@code max-parallel-requests}, {@code rpm}, {@code tpm}, skipped while others are free) in the best (lowest) {@code order} tier of a group that has a usable deployment. Deployments for which {@code coolingDown} is true are skipped, unless all
     * of them are (safety net: never fail without a call).
     */
    public Optional<ProviderResolution> pick(String group, Predicate<String> coolingDown) {
        return pick(group, coolingDown, null);
    }

    /** As {@link #pick(String, Predicate)}, with a per-request strategy ({@code null}: the group's own). */
    public Optional<ProviderResolution> pick(String group, Predicate<String> coolingDown, SelectionStrategy override) {
        return pick(group, coolingDown, override, Set.of());
    }

    /**
     * As above, restricted by request tags (LiteLLM tag routing): deployments sharing a tag with the request; none:
     * the deployments tagged {@code default}; none: the whole group (never fail on tags alone). No tags: no filter.
     */
    public Optional<ProviderResolution> pick(String group, Predicate<String> coolingDown, SelectionStrategy override,
                                             Set<String> requestTags) {
        return pick(group, coolingDown, override, requestTags, Map.of());
    }

    /**
     * Tag filter. {@code !tag} excludes deployments carrying it, {@code &tag} requires it (all of them), plain tags
     * keep deployments sharing at least one. No plain match: the {@code default}-tagged ones. A filter that would
     * empty the group is ignored (never fail on tags alone).
     */
    /** True when one of the deployment's tags equals a wanted tag, or starts with the part before a trailing {@code *}. */
    private boolean hasAny(Entry e, Set<String> wanted) {
        List<java.util.regex.Pattern> rx = tagPatterns.getOrDefault(e.deployment().id(), List.of());
        for (String w : wanted) {
            boolean prefix = w.length() > 1 && w.endsWith("*");
            String p = prefix ? w.substring(0, w.length() - 1) : w;
            for (String t : e.deployment().tags()) {
                if (prefix ? t.startsWith(p) : t.equals(p)) {
                    return true;
                }
            }
            if (!prefix && rx.stream().anyMatch(r -> r.matcher(w).matches())) {
                return true;
            }
        }
        return false;
    }

    private static String groupKey(String group) {
        return group == null ? "" : group.toLowerCase(Locale.ROOT);
    }

    List<Entry> filterByTags(List<Entry> all, Set<String> requestTags) {
        if (all.isEmpty() || tagFilterOff.contains(groupKey(all.get(0).deployment().group()))) {
            return all;
        }
        Set<String> any = new java.util.HashSet<>(), must = new java.util.HashSet<>(), not = new java.util.HashSet<>();
        for (String t : requestTags) {
            if (t.startsWith("!") && t.length() > 1) not.add(t.substring(1));
            else if (t.startsWith("&") && t.length() > 1) must.add(t.substring(1));
            else any.add(t);
        }
        List<Entry> cur = all;
        if (!any.isEmpty()) {
            List<Entry> tagged = cur.stream().filter(e -> hasAny(e, any)).toList();
            if (tagged.isEmpty()) {
                tagged = cur.stream().filter(e -> e.deployment().tags().contains("default")).toList();
            }
            // allow-fail-open: no default either, and no unknown "&" tag hiding a narrower answer -> the untagged deployments
            if (tagged.isEmpty() && failOpenGroups.contains(groupKey(all.get(0).deployment().group()))
                    && must.stream().allMatch(m -> all.stream().anyMatch(e -> hasAny(e, Set.of(m))))) {
                tagged = cur.stream().filter(e -> e.deployment().tags().isEmpty()).toList();
            }
            cur = tagged.isEmpty() ? cur : tagged;
        }
        List<Entry> req = cur.stream().filter(e -> must.stream().allMatch(m -> hasAny(e, Set.of(m)))).toList();
        cur = req.isEmpty() ? cur : req;
        List<Entry> allowed = cur.stream().filter(e -> !hasAny(e, not)).toList();
        return allowed.isEmpty() ? cur : allowed;
    }

    /**
     * As above, with per-request weights (LiteLLM {@code _router_weights}): deployment id (lower case) to weight,
     * replacing the configured weight of the deployments listed; others keep theirs.
     */
    public Optional<ProviderResolution> pick(String group, Predicate<String> coolingDown, SelectionStrategy override,
                                             Set<String> requestTags, Map<String, Double> weights) {
        List<Entry> all = byGroup.get(group == null ? "" : group.toLowerCase(Locale.ROOT));
        if (all == null) {
            return Optional.empty();
        }
        SelectionStrategy chosen = override != null ? override : strategyOf(group);
        List<Entry> pool = pickPipeline.run(new CandidatePipeline.PickRequest(group, requestTags, coolingDown, chosen), all);
        if (chosen == SelectionStrategy.CUSTOM) {
            DeploymentSelector sel = selectorOf(group);
            if (sel != null) {
                final List<Entry> narrowed = pool;
                var picked = sel.select(group, narrowed.stream().map(Entry::deployment).toList());
                List<Entry> one = picked.map(dep -> narrowed.stream().filter(e -> e.deployment().id().equals(dep.id())).toList())
                        .orElse(List.of());
                if (one.isEmpty()) {
                    throw new com.llmate.exception.LlmNoProviderFoundException(null, group);
                }
                return Optional.of(one.get(0).resolution());
            }
        }
        double total = pool.stream().mapToDouble(e -> weightOf(e, weights)).sum();
        double x = random.getAsDouble() * total;
        for (Entry e : pool) {
            x -= weightOf(e, weights);
            if (x < 0) {
                return Optional.of(e.resolution());
            }
        }
        return Optional.of(pool.get(pool.size() - 1).resolution());
    }

    /**
     * The narrowing of a pick, in order: request tags, region, cooldown, soft caps, custom filters, batch size, lowest
     * order tier, strategy. A new candidate rule is one more stage here.
     */
    private final CandidatePipeline pickPipeline = new CandidatePipeline(List.of(
            CandidatePipeline.tags(this::filterByTags),
            CandidatePipeline.region(this::fitRegion),
            CandidatePipeline.healthy(),
            CandidatePipeline.notSaturated(this::saturated),
            CandidatePipeline.customFilters((r, pool) -> customFilters(pickContext(r.group(), r.tags()), pool)),
            CandidatePipeline.batch(this::fitBatch),
            CandidatePipeline.lowestTier(e -> e.deployment().order()),
            CandidatePipeline.strategy(this::narrow)));

    private volatile List<CandidateFilter> candidateFilters = List.of();

    /** Spring injects every {@link CandidateFilter} bean (none is required). */
    @Autowired(required = false)
    public void setCandidateFilters(List<CandidateFilter> filters) {
        this.candidateFilters = filters == null ? List.of() : List.copyOf(filters);
    }

    /** The pick's context: the group and tags, plus the request size and batch size set on this thread. */
    private PickContext pickContext(String group, Set<String> tags) {
        double[] size = requestSize.get();
        Integer n = batchSize.get();
        return new PickContext(group, tags, size == null ? 0 : size[0], size == null ? 0 : size[1], n == null ? 0 : n);
    }

    /** Applies the {@link CandidateFilter} beans in order; an empty answer fails the pick. */
    private List<Entry> customFilters(PickContext ctx, List<Entry> pool) {
        List<CandidateFilter> fs = candidateFilters;
        if (fs.isEmpty()) {
            return pool;
        }
        List<Entry> cur = pool;
        for (CandidateFilter f : fs) {
            Set<String> keep = new java.util.HashSet<>();
            for (Deployment d : f.filter(ctx, cur.stream().map(Entry::deployment).toList())) {
                keep.add(d.id());
            }
            int before = cur.size();
            cur = cur.stream().filter(e -> keep.contains(e.deployment().id())).toList();
            if (cur.isEmpty()) {
                throw new com.llmate.exception.LlmNoDeploymentException(ctx.group(), f.name(), before);
            }
        }
        return cur;
    }

    /**
     * True when {@code group} exists and every deployment a pick could choose (tags, then healthy ones) is at a soft
     * cap: the case where {@link #pick} falls back to a saturated deployment and a queue would rather wait.
     */
    public boolean groupBlocked(String group, Predicate<String> coolingDown, Set<String> requestTags) {
        List<Entry> all = byGroup.get(group == null ? "" : group.toLowerCase(Locale.ROOT));
        if (all == null || all.isEmpty()) {
            return false;
        }
        var req = new CandidatePipeline.PickRequest(group, requestTags, coolingDown, null);
        List<Entry> pool = CandidatePipeline.healthy().apply(req,
                CandidatePipeline.tags(this::filterByTags).apply(req, all));
        return !pool.isEmpty() && pool.stream().allMatch(this::saturated);
    }

    /** A deployment of a group and why it is (not) a candidate of the next pick. */
    public record Candidate(String key, String status) {
    }

    /**
     * Every deployment of {@code group} with its status for the next pick: {@code tag-filtered}, {@code cooldown},
     * {@code limit} (a soft cap reached), {@code budget} (over its provider or deployment budget), {@code lower-order} (a better order tier is available),
     * {@code not-preferred} (the strategy narrows it out) or {@code eligible}. Mirrors the filters of
     * {@link #pick}, including their "never empty the pool" safety nets.
     */
    public List<Candidate> candidates(String group, Predicate<String> coolingDown, SelectionStrategy override,
                                      Set<String> requestTags) {
        List<Entry> all = byGroup.get(group == null ? "" : group.toLowerCase(Locale.ROOT));
        if (all == null) {
            return List.of();
        }
        Map<String, String> status = new java.util.LinkedHashMap<>();
        all.forEach(e -> status.put(e.resolution().describe(), "tag-filtered"));
        var req = new CandidatePipeline.PickRequest(group, requestTags, coolingDown, null);
        List<Entry> cur = CandidatePipeline.tags(this::filterByTags).apply(req, all);
        cur.forEach(e -> status.put(e.resolution().describe(), "cooldown"));
        List<Entry> pool = CandidatePipeline.healthy().apply(req, cur);
        pool.forEach(e -> status.put(e.resolution().describe(),
                budgets.isOver(e.deployment().providerType(), e.deployment().id()) ? "budget" : "limit"));
        pool = CandidatePipeline.notSaturated(this::saturated).apply(req, pool);
        pool.forEach(e -> status.put(e.resolution().describe(), "lower-order"));
        pool = CandidatePipeline.lowestTier((Entry e) -> e.deployment().order()).apply(req, pool);
        pool.forEach(e -> status.put(e.resolution().describe(), "not-preferred"));
        narrow(override != null ? override : strategyOf(group), pool)
                .forEach(e -> status.put(e.resolution().describe(), "eligible"));
        return status.entrySet().stream().map(x -> new Candidate(x.getKey(), x.getValue())).toList();
    }

    /** LiteLLM simple-shuffle: explicit weight, else rpm, else tpm, else uniform. */
    private static double effectiveWeight(LlmateProperties.ModelEntry e) {
        if (e.getWeight() != null) {
            return e.getWeight();
        }
        return e.getRpm() > 0 ? e.getRpm() : e.getTpm() > 0 ? e.getTpm() : 1.0;
    }

    private static double weightOf(Entry e, Map<String, Double> weights) {
        Double w = weights == null ? null : weights.get(e.deployment().id());
        return w != null && w >= 0 ? w : e.deployment().weight();
    }

    /** True when the deployment behind {@code key} ({@code id/model}) is at one of its caps. Unknown keys: false. */
    public boolean limitReached(String key) {
        for (List<Entry> l : byGroup.values()) {
            for (Entry e : l) {
                if (e.resolution().describe().equals(key)) {
                    return saturated(e);
                }
            }
        }
        return false;
    }

    /** The deployment behind {@code key} ({@code id/model}), or null for an unknown key. */
    public Deployment deploymentOf(String key) {
        for (List<Entry> l : byGroup.values()) {
            for (Entry e : l) {
                if (e.resolution().describe().equals(key)) {
                    return e.deployment();
                }
            }
        }
        return null;
    }

    /** One of the configured extra limits of a deployment: 0 = itpm, 1 = otpm, 2 = rpd, 3 = tpd (0 when not set). */
    public int extraLimit(Deployment d, int which) {
        long[] x = extraLimits.get(d.id());
        return x == null ? 0 : (int) Math.min(Integer.MAX_VALUE, x[which]);
    }

    /** Indexes of {@link #remaining}. */
    public static final int REMAINING_REQUESTS = 0, REMAINING_TOKENS = 1, REMAINING_INPUT_TOKENS = 2,
            REMAINING_OUTPUT_TOKENS = 3, REMAINING_REQUESTS_DAY = 4, REMAINING_TOKENS_DAY = 5;

    /**
     * Remaining budget of a deployment: {@code {rpm, tpm, itpm, otpm, rpd, tpd}} (the indexes above), each -1 when that
     * cap is not configured, never below 0. The minute windows are the current minute, the day windows the UTC day.
     * Feeds the {@code x-ratelimit-remaining-*} headers and the gauges.
     */
    public long[] remaining(Deployment d) {
        String key = d.id() + "/" + d.model();
        long[] x = extraLimits.getOrDefault(d.id(), new long[4]);
        return new long[] {
                d.rpm() > 0 ? Math.max(0, d.rpm() - stats.requestsLastMinute(key)) : -1,
                d.tpm() > 0 ? Math.max(0, d.tpm() - stats.tokensLastMinute(key)) : -1,
                x[0] > 0 ? Math.max(0, x[0] - stats.inputTokensLastMinute(key)) : -1,
                x[1] > 0 ? Math.max(0, x[1] - stats.outputTokensLastMinute(key)) : -1,
                x[2] > 0 ? Math.max(0, x[2] - stats.requestsToday(key)) : -1,
                x[3] > 0 ? Math.max(0, x[3] - stats.tokensToday(key)) : -1};
    }

    /** Spend of providers and deployments in their budget windows. */
    public Budgets budgets() {
        return budgets;
    }

    private boolean saturated(Entry e) {
        Deployment d = e.deployment();
        String key = e.resolution().describe();
        long[] x = extraLimits.get(d.id());
        if (x != null && ((x[0] > 0 && stats.inputTokensLastMinute(key) >= x[0])
                || (x[1] > 0 && stats.outputTokensLastMinute(key) >= x[1])
                || (x[2] > 0 && stats.requestsToday(key) >= x[2])
                || (x[3] > 0 && stats.tokensToday(key) >= x[3]))) {
            return true;
        }
        return budgets.isOver(d.providerType(), d.id()) || (d.maxParallelRequests() > 0 && stats.inFlight(key) >= d.maxParallelRequests())
                || (d.rpm() > 0 && stats.requestsLastMinute(key) >= d.rpm())
                || (d.tpm() > 0 && stats.tokensLastMinute(key) >= d.tpm());
    }

    /** Keeps the candidates the strategy prefers; the weighted random pick then breaks the ties. */
    private List<Entry> narrow(SelectionStrategy strategy, List<Entry> pool) {
        return RoutingStrategies.of(strategy).narrow(strategyProbes, pool);
    }

    /** The live numbers the built-in strategies read, keyed by the deployment's stats key. */
    private final RoutingStrategy.Probes strategyProbes = new RoutingStrategy.Probes() {
        @Override
        public int inFlight(Entry e) {
            return stats.inFlight(e.resolution().describe());
        }

        @Override
        public double latency(Entry e) {
            return stats.latency(e.resolution().describe());
        }

        @Override
        public double cost(Entry e) {
            return effectiveCost(e.deployment());
        }

        @Override
        public long tokensLastMinute(Entry e) {
            return stats.tokensLastMinute(e.resolution().describe());
        }

        @Override
        public int requestsLastMinute(Entry e) {
            return stats.requestsLastMinute(e.resolution().describe());
        }

        @Override
        public double latencyBuffer() {
            return latencyBuffer;
        }
    };

    public boolean affinityEnabled() {
        return affinityEnabled && affinityTtlMs > 0;
    }

    /** True when prompt-prefix pins are on ({@code llmate.routing.prompt-cache-affinity}). */
    public boolean promptCacheAffinity() {
        return promptCacheTtlMs > 0 && promptCacheAffinity;
    }

    /** True when a pin key of either kind can be stored. */
    public boolean anyAffinity() {
        return affinityEnabled() || promptCacheAffinity();
    }

    /** Affinity checks per group ({@code affinity-groups}), lower-case group names; a group absent here uses both switches. */
    private final Map<String, Set<String>> affinityKinds = new java.util.concurrent.ConcurrentHashMap<>();

    private static Set<String> parseAffinityKinds(String group, List<String> kinds) {
        Set<String> out = new java.util.HashSet<>();
        for (String k : kinds == null ? List.<String>of() : kinds) {
            String n = k == null ? "" : k.trim().toLowerCase(Locale.ROOT);
            if (!"session".equals(n) && !"prompt-caching".equals(n) && !"tenant".equals(n)) {
                throw new IllegalStateException("llmate.routing.affinity-groups." + group + ": unknown check '" + k
                        + "' (session, prompt-caching, tenant)");
            }
            out.add(n);
        }
        return out;
    }

    /**
     * True when the session pin ({@code prompt=false}) or the prompt-prefix pin ({@code prompt=true}) applies to
     * {@code group}: its global switch is on and, when the group is listed in {@code affinity-groups}, that list names it.
     */
    public boolean affinityKindEnabled(String group, boolean prompt) {
        return affinityKindEnabled(group, prompt ? "prompt-caching" : "session");
    }

    /** As {@link #affinityKindEnabled(String, boolean)} for the check named {@code kind} (session, prompt-caching, tenant). */
    public boolean affinityKindEnabled(String group, String kind) {
        boolean global = switch (kind) {
            case "prompt-caching" -> promptCacheAffinity();
            case "tenant" -> tenantAffinity && affinityTtlMs > 0;
            default -> affinityEnabled();
        };
        if (!global) {
            return false;
        }
        Set<String> kinds = group == null ? null : affinityKinds.get(group.toLowerCase(Locale.ROOT));
        return kinds == null || kinds.contains(kind);
    }

    /** Prefix of the pin keys derived from a prompt prefix (never a client session id: those are trimmed, this is internal). */
    public static final String PROMPT_KEY = "~pc~";
    /** Prefix of the pin keys derived from the tenant id of a request (LiteLLM API-key affinity, with tenant as the key). */
    public static final String TENANT_KEY = "~tenant~";

    private static String pinKey(String group, String session) {
        return (group == null ? "" : group.toLowerCase(Locale.ROOT)) + "\u0000" + session;
    }

    /**
     * The deployment this session is pinned to, when the pin is alive, the deployment is still in the group, passes
     * the tag filter and is not cooling down. Expired pins are dropped.
     */
    public Optional<ProviderResolution> pinned(String group, String session, Predicate<String> coolingDown,
                                               Set<String> requestTags) {
        Object[] local = pins.get(pinKey(group, session));
        final Object[] pin = local != null ? local : sharedPin(group, session);
        if (pin == null) {
            return Optional.empty();
        }
        if ((long) pin[1] <= clock.getAsLong()) {
            pins.remove(pinKey(group, session));
            return Optional.empty();
        }
        List<Entry> all = byGroup.get(group == null ? "" : group.toLowerCase(Locale.ROOT));
        if (all == null) {
            return Optional.empty();
        }
        List<Entry> allowed = requestTags == null || requestTags.isEmpty() ? all : filterByTags(all, requestTags);
        return allowed.stream().filter(e -> e.resolution().describe().equals(pin[0]))
                .filter(e -> !coolingDown.test(e.resolution().describe())).filter(e -> !saturated(e))
                .map(Entry::resolution).findFirst();
    }

    /** Pins {@code session} to {@code target} (a deployment of {@code group}) for the affinity TTL. */
    public void pin(String group, String session, ProviderResolution target) {
        String kind = session == null ? "session" : session.startsWith(PROMPT_KEY) ? "prompt-caching"
                : session.startsWith(TENANT_KEY) ? "tenant" : "session";
        if (!affinityKindEnabled(group, kind) || target == null || target.group() == null
                || !target.group().equalsIgnoreCase(group)) {
            return;
        }
        long ttlMs = kind.equals("prompt-caching") ? promptCacheTtlMs : affinityTtlMs;
        if (pins.size() > 10_000) {
            long now = clock.getAsLong();
            pins.values().removeIf(p -> (long) p[1] <= now);
        }
        pins.put(pinKey(group, session), new Object[] {target.describe(), clock.getAsLong() + ttlMs});
        com.llmate.store.SharedStore st = sharedPins;
        if (st != null) {
            try {
                st.set(sharedPinKey(group, session), target.describe(), Duration.ofMillis(ttlMs));
            } catch (RuntimeException e) {
                log.debug("LLMate: pin not written to the shared store: {}", e.toString());
            }
        }
    }

    private volatile com.llmate.store.SharedStore sharedPins;

    /** Session pins also live in {@code store} ({@code deployment_affinity:v1:session:{group}:unscoped:{session}}, LiteLLM's spelling; LLMate has no caller scope), so every instance keeps a session on its deployment; a read extends the ttl. */
    public void useSharedPins(com.llmate.store.SharedStore store) {
        this.sharedPins = store;
    }

    private static String sharedPinKey(String group, String session) {
        return "deployment_affinity:v1:session:" + (group == null ? "" : group.toLowerCase(Locale.ROOT)) + ":unscoped:" + session;
    }

    /** The pin another instance wrote (remembered locally), or null. */
    private Object[] sharedPin(String group, String session) {
        com.llmate.store.SharedStore st = sharedPins;
        if (st == null) {
            return null;
        }
        try {
            String key = sharedPinKey(group, session);
            Optional<String> v = st.get(key);
            if (v.isEmpty()) {
                return null;
            }
            st.expire(key, Duration.ofMillis(affinityTtlMs));
            Object[] pin = {v.get(), clock.getAsLong() + affinityTtlMs};
            pins.put(pinKey(group, session), pin);
            return pin;
        } catch (RuntimeException e) {
            log.debug("LLMate: pin not read from the shared store: {}", e.toString());
            return null;
        }
    }

    /** Call timeout configured on a deployment (by id), or null. */
    public Duration timeoutOf(String deploymentId) {
        return timeouts.get(deploymentId);
    }

    /** False when the deployment is configured with {@code stream-usage=false}. */
    public boolean streamUsage(String deploymentId) {
        return !noStreamUsage.contains(deploymentId);
    }

    /** Retry budget configured on a deployment (by id), or null. */
    public Integer numRetriesOf(String deploymentId) {
        return numRetries.get(deploymentId);
    }

    /** First-chunk timeout configured on a deployment (by id), or null. */
    public Duration streamTimeoutOf(String deploymentId) {
        return streamTimeouts.get(deploymentId);
    }

    /** Max gap between stream chunks configured on a deployment (by id), or null. */
    public Duration streamIdleTimeoutOf(String deploymentId) {
        return streamIdleTimeouts.get(deploymentId);
    }

    /** The deployment behind a {@code served-by} value ({@code <id>/<model>}); absent for plain provider routes. */
    public Optional<Deployment> deploymentOfServedBy(String servedBy) {
        if (servedBy == null) {
            return Optional.empty();
        }
        int slash = servedBy.indexOf('/');
        String id = slash < 0 ? servedBy : servedBy.substring(0, slash);
        return byGroup.values().stream().flatMap(List::stream).map(Entry::deployment)
                .filter(d -> d.id().equalsIgnoreCase(id)).findFirst();
    }

    /** Scheme, host and port of a base URL: no user info, path or query (safe to expose in a header); null if none. */
    public static String apiBaseHost(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return null;
        }
        try {
            java.net.URI u = java.net.URI.create(baseUrl.trim());
            if (u.getScheme() == null || u.getHost() == null) {
                return null;
            }
            return u.getScheme() + "://" + u.getHost() + (u.getPort() >= 0 ? ":" + u.getPort() : "");
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The deployment a resolution points to (absent for plain provider/model routes). */
    public Optional<Deployment> deploymentOf(ProviderResolution r) {
        if (r == null || r.resolvedProvider() == null) {
            return Optional.empty();
        }
        return byGroup.values().stream().flatMap(List::stream).map(Entry::deployment)
                .filter(d -> d.id().equalsIgnoreCase(r.resolvedProvider())).findFirst();
    }

    /**
     * USD (or any unit) per million tokens {input, output} for the response cost: deployment input / output price,
     * else the deployment's blended price for both, else the catalogue entry of the upstream model. Empty = unpriced.
     */
    /** {@code "deployment"} when the price of the deployment is configured on it, {@code "catalogue"} when it comes from the catalogue, else null. */
    public String priceSource(Deployment d) {
        if (prices.containsKey(d.id()) || costs.containsKey(d.id()) || cacheOnlyPrices.containsKey(d.id())) {
            return "deployment";
        }
        return info(d).filter(i -> i.inCost() != null || i.outCost() != null).isPresent() ? "catalogue" : null;
    }

    public Optional<double[]> price(ProviderResolution r) {
        return price(deploymentOf(r), r);
    }

    /** {@link #price(ProviderResolution)} of a known deployment. */
    public Optional<double[]> price(Deployment d) {
        return price(Optional.of(d), null);
    }

    private Optional<double[]> price(Optional<Deployment> d, ProviderResolution r) {
        if (d.isPresent()) {
            double[] p = prices.get(d.get().id());
            if (p != null) {
                return Optional.of(p);
            }
            Double blended = costs.get(d.get().id());
            if (blended != null) {
                return Optional.of(new double[] {blended, blended});
            }
        }
        String provider = d.map(Deployment::providerType).orElseGet(() -> r.resolvedProvider());
        String model = d.map(Deployment::model).orElseGet(() -> r.resolvedModel());
        Optional<double[]> catalogue = (d.isPresent() ? info(d.get()) : catalog.find(provider, model))
                .filter(i -> i.inCost() != null || i.outCost() != null).map(DeploymentRegistry::priceOf);
        double[] cache = d.map(x -> cacheOnlyPrices.get(x.id())).orElse(null);
        if (cache == null) {
            return catalogue;
        }
        // cache prices set on the deployment win over the catalogue's cache prices; its base prices stay the catalogue's
        return catalogue.map(c -> {
            double[] out = c.clone();
            for (int k = 0; k < 2; k++) {
                if (!Double.isNaN(cache[k])) {
                    out[2 + k] = cache[k];
                }
            }
            return out;
        });
    }

    /** {input, output, cacheRead, cacheWrite[, tierTokens, inAbove, outAbove, cacheReadAbove, cacheWriteAbove]}, NaN = unknown. */
    private static double[] priceOf(ModelCatalog.Info i) {
        double[] base = {i.inCost() == null ? 0 : i.inCost(), i.outCost() == null ? 0 : i.outCost(),
                nan(i.cacheReadCost()), nan(i.cacheWriteCost())};
        if (i.tierTokens() == null) {
            return base;
        }
        return new double[] {base[0], base[1], base[2], base[3], i.tierTokens(), nan(i.inCostAbove()), nan(i.outCostAbove()),
                nan(i.cacheReadCostAbove()), nan(i.cacheWriteCostAbove())};
    }

    private static double nan(Double d) {
        return d == null ? Double.NaN : d;
    }

    /** Size of the request being routed on this thread ({prompt tokens, output tokens}) for the lowest-cost pick; null = unknown. */
    private final ThreadLocal<double[]> requestSize = new ThreadLocal<>();

    /** Runs {@code pick} with the request size known, so the {@code lowest-cost} strategy prices this request. */
    public <T> T withRequestSize(double promptTokens, double outputTokens, java.util.function.Supplier<T> pick) {
        double[] before = requestSize.get();
        requestSize.set(new double[] {promptTokens, outputTokens});
        try {
            return pick.get();
        } finally {
            if (before == null) {
                requestSize.remove();
            } else {
                requestSize.set(before);
            }
        }
    }

    /** Configured price per million tokens of a deployment, or null when unpriced. */
    public Double costOf(String deploymentId) {
        return costs.get(deploymentId);
    }

    /**
     * Configured blended price, else the mean of the configured input / output prices, else the catalogue's blended
     * price, else MAX_VALUE (unpriced sorts last).
     */
    private double effectiveCost(Deployment d) {
        double[] size = requestSize.get();
        if (size != null) {
            // cost of THIS request: input price x estimated prompt tokens + output price x expected output tokens
            double[] p = prices.get(d.id());
            if (p == null && costs.get(d.id()) != null) {
                p = new double[] {costs.get(d.id()), costs.get(d.id())};
            }
            if (p == null) {
                p = info(d).filter(i -> i.inCost() != null || i.outCost() != null).map(DeploymentRegistry::priceOf).orElse(null);
            }
            if (p != null) {
                return p[0] * size[0] + p[1] * size[1];
            }
            return Double.MAX_VALUE;
        }
        Double configured = costs.get(d.id());
        if (configured == null && prices.containsKey(d.id())) {
            double[] p = prices.get(d.id());
            configured = (p[0] + p[1]) / 2;
        }
        if (configured != null) {
            return configured;
        }
        return info(d).map(ModelCatalog.Info::blendedCost).orElse(Double.MAX_VALUE);
    }

    private static Map<String, String> providerOptions(LlmateProperties.ModelEntry e) {
        Map<String, String> o = new java.util.HashMap<>();
        if (e.getApiVersion() != null && !e.getApiVersion().isBlank()) {
            o.put(Deployment.API_VERSION, e.getApiVersion().trim());
        }
        if (e.getOrganization() != null && !e.getOrganization().isBlank()) {
            o.put(Deployment.ORGANIZATION, e.getOrganization().trim());
        }
        if (e.getAzureAdToken() != null && !e.getAzureAdToken().isBlank()) {
            o.put(Deployment.AZURE_AD_TOKEN, e.getAzureAdToken().trim());
        }
        LlmateProperties.AzureAd ad = e.getAzureAd();
        if (ad != null) {
            putIfNotBlank(o, Deployment.AZURE_AD_TENANT_ID, ad.getTenantId());
            putIfNotBlank(o, Deployment.AZURE_AD_CLIENT_ID, ad.getClientId());
            putIfNotBlank(o, Deployment.AZURE_AD_CLIENT_SECRET, ad.getClientSecret());
            putIfNotBlank(o, Deployment.AZURE_AD_LOGIN_URL, ad.getLoginUrl());
        }
        return o;
    }

    private static void putIfNotBlank(Map<String, String> o, String key, String v) {
        if (v != null && !v.isBlank()) {
            o.put(key, v.trim());
        }
    }

    /** Catalogue entry of a deployment: its {@code model-info-key} if set, else {@code providerType/model}. */
    public Optional<ModelCatalog.Info> info(Deployment d) {
        String key = modelInfoKeys.get(d.id());
        Optional<ModelCatalog.Info> base = key != null ? catalog.find(null, key) : catalog.find(d.providerType(), d.model());
        Boolean[] o = capabilityOverrides.get(d.id());
        if (o == null) {
            return base;
        }
        // an override with no catalogue entry: the flags not set stay permissive (unknown model = allowed)
        ModelCatalog.Info i = base.orElse(new ModelCatalog.Info(null, null, null, "chat", true, true, true));
        return Optional.of(new ModelCatalog.Info(i.maxInputTokens(), i.inCost(), i.outCost(), i.mode(),
                o[0] != null ? o[0] : i.vision(), o[1] != null ? o[1] : i.tools(), o[2] != null ? o[2] : i.json(),
                i.cacheReadCost(), i.cacheWriteCost(), i.tierTokens(), i.inCostAbove(), i.outCostAbove(),
                i.cacheReadCostAbove(), i.cacheWriteCostAbove(), i.imageCost(), i.charCost(), i.imageCostBySize(), o[4] != null ? o[4] : i.reasoning(), i.secondCost(), o[3] != null ? o[3] : i.audioInput(),
                i.assistantPrefill(), i.audioInCost(), o.length > 5 && o[5] != null ? o[5] : i.videoInput()));
    }

    /** Context window configured on the deployment a resolution points to, or null. */
    public Integer maxInputTokensOf(ProviderResolution r) {
        return maxInputTokens.get(r.resolvedProvider());
    }

    /** Context window of a deployment: its own {@code max-input-tokens}, else the catalogue's; null if unknown. */
    public Integer maxInputTokensOf(Deployment d) {
        Integer w = maxInputTokens.get(d.id());
        return w != null ? w : info(d).map(ModelCatalog.Info::maxInputTokens).orElse(null);
    }

    /** Largest completion of a deployment: its own {@code max-output-tokens}; null if not set. */
    public Integer maxOutputTokensOf(Deployment d) {
        return maxOutputTokens.get(d.id());
    }

    /** True when the window shown by {@link #maxInputTokensOf(Deployment)} comes from the deployment itself. */
    public boolean hasOwnMaxInputTokens(String deploymentId) {
        return maxInputTokens.containsKey(deploymentId);
    }

    public ModelCatalog catalog() {
        return catalog;
    }

    public DeploymentStats stats() {
        return stats;
    }

    public SelectionStrategy strategy() {
        return strategy;
    }

    /** The strategy of a group: its {@code group-strategy} override, else the router default. */
    public SelectionStrategy strategyOf(String group) {
        return groupStrategies.getOrDefault(group == null ? "" : group.toLowerCase(Locale.ROOT), strategy);
    }

    /** The other deployments of the group of {@code of}, in config order (empty when it is not a deployment). */
    public List<ProviderResolution> siblings(ProviderResolution of) {
        return siblings(of, Set.of());
    }

    /**
     * As above; with request tags, siblings that pass the tag filter come first (then the others, so a tag never
     * removes a failover target), each part ordered by tier.
     */
    public List<ProviderResolution> siblings(ProviderResolution of, Set<String> tags) {
        if (of == null || of.group() == null) {
            return List.of();
        }
        List<Entry> all = byGroup.getOrDefault(of.group().toLowerCase(Locale.ROOT), List.of());
        Set<Entry> matching = tags == null || tags.isEmpty() ? new java.util.HashSet<>(all)
                : new java.util.HashSet<>(filterByTags(all, tags));
        List<Entry> sorted = all.stream()
                .filter(e -> !e.resolution().describe().equals(of.describe()))
                .sorted(Comparator.<Entry>comparingInt(e -> matching.contains(e) ? 0 : 1)
                        .thenComparingInt(e -> e.deployment().order())).toList();
        if (weightedFailover) {
            sorted = weightedWithinTiers(sorted, matching);
        }
        SelectionStrategy st = strategyOf(of.group());
        if (st != SelectionStrategy.SIMPLE_SHUFFLE) {
            sorted = preferredFirstWithinTiers(sorted, matching, st);
        }
        return sorted.stream().map(Entry::resolution).toList();
    }

    /**
     * Within each (tag match, order) tier, the deployments the group's selection strategy prefers (least busy, lowest
     * latency, ...) come first, so a failover or immediate re-pick follows the strategy; the rest keep their order.
     */
    private List<Entry> preferredFirstWithinTiers(List<Entry> sorted, Set<Entry> matching, SelectionStrategy st) {
        List<Entry> out = new ArrayList<>();
        int i = 0;
        while (i < sorted.size()) {
            int j = i;
            Entry h = sorted.get(i);
            while (j < sorted.size() && matching.contains(sorted.get(j)) == matching.contains(h)
                    && sorted.get(j).deployment().order() == h.deployment().order()) {
                j++;
            }
            List<Entry> tier = sorted.subList(i, j);
            List<Entry> preferred = narrow(st, tier);
            out.addAll(preferred);
            tier.stream().filter(e -> !preferred.contains(e)).forEach(out::add);
            i = j;
        }
        return out;
    }

    /** Re-orders each (tag match, order) tier by repeated weighted random draws without replacement. */
    private List<Entry> weightedWithinTiers(List<Entry> sorted, Set<Entry> matching) {
        List<Entry> out = new ArrayList<>();
        int i = 0;
        while (i < sorted.size()) {
            int j = i;
            Entry h = sorted.get(i);
            while (j < sorted.size() && matching.contains(sorted.get(j)) == matching.contains(h)
                    && sorted.get(j).deployment().order() == h.deployment().order()) {
                j++;
            }
            List<Entry> tier = new ArrayList<>(sorted.subList(i, j));
            while (!tier.isEmpty()) {
                double total = tier.stream().mapToDouble(e -> e.deployment().weight()).sum();
                double x = random.getAsDouble() * total;
                int k = 0;
                for (; k < tier.size() - 1; k++) {
                    x -= tier.get(k).deployment().weight();
                    if (x < 0) {
                        break;
                    }
                }
                out.add(tier.remove(k));
            }
            i = j;
        }
        return out;
    }
}
