package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderClientFactory;
import com.llmate.provider.ProviderRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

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
    private final Map<String, Double> costs = new java.util.HashMap<>();
    private final Map<String, List<Entry>> byGroup = new LinkedHashMap<>();
    private final DoubleSupplier random;
    private final SelectionStrategy strategy;
    /** group (lower case) to its own strategy; groups not listed use {@link #strategy}. */
    private final Map<String, SelectionStrategy> groupStrategies = new HashMap<>();
    private final DeploymentStats stats = new DeploymentStats();
    /** One wildcard deployment ({@code provider/*}) per provider enabled through {@code llmate.providers.*}. */
    private final List<Deployment> implicit = new ArrayList<>();

    /** (group + session) to the pinned deployment key and its expiry in epoch ms. */
    private final Map<String, Object[]> pins = new java.util.concurrent.ConcurrentHashMap<>();
    java.util.function.LongSupplier clock = System::currentTimeMillis;
    private final boolean affinityEnabled;
    private final long affinityTtlMs;

    record Entry(Deployment deployment, ProviderResolution resolution) { }

    @Autowired
    public DeploymentRegistry(LlmateProperties props, ProviderRegistry providers, List<ProviderClientFactory> factories) {
        this(props, providers, factories, () -> ThreadLocalRandom.current().nextDouble());
    }

    public DeploymentRegistry(LlmateProperties props, ProviderRegistry providers, List<ProviderClientFactory> factories,
                              DoubleSupplier random) {
        this.random = random;
        this.affinityEnabled = props.getRouting().isAffinityEnabled();
        this.affinityTtlMs = props.getRouting().getAffinityTtl() == null ? 0 : props.getRouting().getAffinityTtl().toMillis();
        this.strategy = SelectionStrategy.parse(props.getRouting().getStrategy());
        props.getRouting().getGroupStrategy().forEach((g, v) ->
                groupStrategies.put(g.toLowerCase(Locale.ROOT), SelectionStrategy.parse(v)));
        providers.all().stream().map(LlmProviderAdapter::providerId)
                .sorted().forEach(id -> implicit.add(Deployment.wildcard(id.toLowerCase(Locale.ROOT))));
        Map<String, ProviderClientFactory> byType = new HashMap<>();
        factories.forEach(f -> byType.put(f.providerType(), f));
        Set<String> ids = new HashSet<>();
        Map<String, Integer> perGroup = new HashMap<>();
        int index = 0;
        for (LlmateProperties.ModelEntry e : props.getModelList()) {
            index++;
            String where = "llmate.model-list[" + (index - 1) + "]";
            try {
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
            if (e.getWeight() != null && !(e.getWeight() > 0)) {
                throw new IllegalStateException(where + ": 'weight' must be > 0");
            }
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
            Deployment d = new Deployment(id, group, f.providerType(), e.getModel().trim(), e.getApiKey(),
                    e.getBaseUrl().trim(), effectiveWeight(e), e.getOrder(),
                    e.getMaxParallelRequests(), e.getRpm(), e.getTpm(), e.getCooldownTime(),
                    e.getTags().stream().filter(t -> t != null && !t.isBlank())
                            .map(t -> t.trim().toLowerCase(Locale.ROOT)).collect(java.util.stream.Collectors.toSet()));
            LlmProviderAdapter adapter = f.create(d);
            providers.register(adapter);
            byGroup.computeIfAbsent(group.toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                    .add(new Entry(d, new ProviderResolution(adapter, id, d.model(), group)));
            if (e.getCostPerMillionTokens() != null) {
                if (e.getCostPerMillionTokens() < 0) {
                    throw new IllegalStateException(where + ": 'cost-per-million-tokens' must be >= 0");
                }
                costs.put(id, e.getCostPerMillionTokens());
            }
            log.info("LLMate deployment {}", d);
            } catch (IllegalStateException | IllegalArgumentException ex) {
                if (!props.getRouting().isIgnoreInvalidDeployments()) {
                    throw ex;
                }
                log.warn("LLMate: ignoring invalid deployment, {}", ex.getMessage());
            }
        }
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
        return name != null && byGroup.containsKey(name.toLowerCase(Locale.ROOT));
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
    private static boolean hasAny(Entry e, Set<String> wanted) {
        for (String w : wanted) {
            boolean prefix = w.length() > 1 && w.endsWith("*");
            String p = prefix ? w.substring(0, w.length() - 1) : w;
            for (String t : e.deployment().tags()) {
                if (prefix ? t.startsWith(p) : t.equals(p)) {
                    return true;
                }
            }
        }
        return false;
    }

    static List<Entry> filterByTags(List<Entry> all, Set<String> requestTags) {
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
        if (requestTags != null && !requestTags.isEmpty()) {
            all = filterByTags(all, requestTags);
        }
        List<Entry> healthy = all.stream().filter(e -> !coolingDown.test(e.resolution().describe())).toList();
        List<Entry> pool = healthy.isEmpty() ? all : healthy;
        // soft parallel / rpm / tpm caps: skip saturated deployments while others are free (safety net: never empty the pool)
        List<Entry> free = pool.stream().filter(e -> !saturated(e)).toList();
        pool = free.isEmpty() ? pool : free;
        int tier = pool.stream().mapToInt(e -> e.deployment().order()).min().orElse(1);
        pool = narrow(override != null ? override : strategyOf(group), pool.stream().filter(e -> e.deployment().order() == tier).toList());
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

    private boolean saturated(Entry e) {
        Deployment d = e.deployment();
        String key = e.resolution().describe();
        return (d.maxParallelRequests() > 0 && stats.inFlight(key) >= d.maxParallelRequests())
                || (d.rpm() > 0 && stats.requestsLastMinute(key) >= d.rpm())
                || (d.tpm() > 0 && stats.tokensLastMinute(key) >= d.tpm());
    }

    /** Keeps the candidates the strategy prefers; the weighted random pick then breaks the ties. */
    private List<Entry> narrow(SelectionStrategy strategy, List<Entry> pool) {
        return switch (strategy) {
            case SIMPLE_SHUFFLE -> pool;
            case LEAST_BUSY -> {
                int min = pool.stream().mapToInt(e -> stats.inFlight(e.resolution().describe())).min().orElse(0);
                yield pool.stream().filter(e -> stats.inFlight(e.resolution().describe()) == min).toList();
            }
            case LOWEST_LATENCY -> {
                // no sample (-1) sorts first so every deployment gets measured
                double min = pool.stream().mapToDouble(e -> stats.latency(e.resolution().describe())).min().orElse(-1);
                yield pool.stream().filter(e -> stats.latency(e.resolution().describe()) == min).toList();
            }
            case LOWEST_COST -> {
                java.util.function.ToDoubleFunction<Entry> c = e -> costs.getOrDefault(e.deployment().id(), Double.MAX_VALUE);
                double min = pool.stream().mapToDouble(c).min().orElse(Double.MAX_VALUE);
                yield pool.stream().filter(e -> c.applyAsDouble(e) == min).toList();
            }
            case LOWEST_USAGE -> {
                long minTok = pool.stream().mapToLong(e -> stats.tokensLastMinute(e.resolution().describe())).min().orElse(0);
                List<Entry> byTok = pool.stream()
                        .filter(e -> stats.tokensLastMinute(e.resolution().describe()) == minTok).toList();
                int minReq = byTok.stream().mapToInt(e -> stats.requestsLastMinute(e.resolution().describe())).min().orElse(0);
                yield byTok.stream().filter(e -> stats.requestsLastMinute(e.resolution().describe()) == minReq).toList();
            }
        };
    }

    public boolean affinityEnabled() {
        return affinityEnabled && affinityTtlMs > 0;
    }

    private static String pinKey(String group, String session) {
        return (group == null ? "" : group.toLowerCase(Locale.ROOT)) + "\u0000" + session;
    }

    /**
     * The deployment this session is pinned to, when the pin is alive, the deployment is still in the group, passes
     * the tag filter and is not cooling down. Expired pins are dropped.
     */
    public Optional<ProviderResolution> pinned(String group, String session, Predicate<String> coolingDown,
                                               Set<String> requestTags) {
        Object[] pin = pins.get(pinKey(group, session));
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
        if (!affinityEnabled() || target == null || target.group() == null || !target.group().equalsIgnoreCase(group)) {
            return;
        }
        if (pins.size() > 10_000) {
            long now = clock.getAsLong();
            pins.values().removeIf(p -> (long) p[1] <= now);
        }
        pins.put(pinKey(group, session), new Object[] {target.describe(), clock.getAsLong() + affinityTtlMs});
    }

    /** Configured price per million tokens of a deployment, or null when unpriced. */
    public Double costOf(String deploymentId) {
        return costs.get(deploymentId);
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
        return all.stream()
                .sorted(Comparator.<Entry>comparingInt(e -> matching.contains(e) ? 0 : 1)
                        .thenComparingInt(e -> e.deployment().order()))
                .map(Entry::resolution).filter(r -> !r.describe().equals(of.describe())).toList();
    }
}
