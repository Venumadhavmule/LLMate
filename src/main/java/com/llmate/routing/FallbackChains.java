package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmFailureKind;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Fallback chain lookup (port of LiteLLM {@code router-core/src/fallback.rs}, simplified to
 * LLMate's names).
 *
 * <p>Three families of chains exist:
 * <ul>
 * <li>regular {@code llmate.routing.fallback-chains.<group>} (+ the legacy flat {@code fallbacks}
 * list, appended to {@code *});</li>
 * <li>{@code context-window-fallbacks.<group>}, used only for a context-window overflow;</li>
 * <li>{@code content-policy-fallbacks.<group>}, used only for a content-policy violation.</li>
 * </ul>
 * A typed failure never falls back to the regular chain (same as LiteLLM, which raises when no
 * typed chain is configured).
 *
 * <p>Lookup keys are tried in order (requested name as written, then "provider/model", then the
 * bare model), then {@code *}.
 */
public final class FallbackChains {

    public static final String DEFAULT_KEY = "*";

    private final Map<String, List<String>> regular;
    private final Map<String, List<String>> contextWindow;
    private final Map<String, List<String>> contentPolicy;
    private final int maxFallbacks;
    private final boolean fallbackOnBadRequest;
    private final boolean fallbackOnUnsupportedParams;

    public FallbackChains(LlmateProperties props) {
        LlmateProperties.RoutingConfig r = props.getRouting();
        Map<String, List<String>> reg = new LinkedHashMap<>();
        r.getFallbackChains().forEach((k, v) -> reg.put(norm(k), new ArrayList<>(v)));
        // legacy flat list is the default chain
        List<String> legacy = r.getFallbacks();
        if (legacy != null && !legacy.isEmpty()) {
            reg.computeIfAbsent(DEFAULT_KEY, k -> new ArrayList<>()).addAll(legacy);
        }
        this.regular = reg;
        this.contextWindow = normalize(r.getContextWindowFallbacks());
        this.contentPolicy = normalize(r.getContentPolicyFallbacks());
        this.maxFallbacks = Math.max(0, r.getMaxFallbacks());
        this.fallbackOnBadRequest = r.isFallbackOnBadRequest();
        this.fallbackOnUnsupportedParams = r.isFallbackOnUnsupportedParams();
    }

    private static Map<String, List<String>> normalize(Map<String, List<String>> in) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        in.forEach((k, v) -> out.put(norm(k), new ArrayList<>(v)));
        return out;
    }

    private static String norm(String key) {
        return key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
    }

    /** Every configured chain as {@code family:group -> targets}, for startup validation. */
    public Map<String, List<String>> allEntries() {
        Map<String, List<String>> all = new LinkedHashMap<>();
        regular.forEach((k, v) -> all.put("fallback-chains." + k, v));
        contextWindow.forEach((k, v) -> all.put("context-window-fallbacks." + k, v));
        contentPolicy.forEach((k, v) -> all.put("content-policy-fallbacks." + k, v));
        return all;
    }

    /**
     * Every target reachable from {@code name} through fallback chains (LiteLLM {@code reach.rs}), breadth first, each
     * once: {@code {name, depth, from, via}} with {@code via} the chain family ({@code fallback-chains},
     * {@code context-window-fallbacks} or {@code content-policy-fallbacks}). {@code name} itself is not listed.
     */
    public List<Map<String, Object>> reach(String name) {
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        seen.add(norm(name));
        java.util.ArrayDeque<Object[]> queue = new java.util.ArrayDeque<>();
        queue.add(new Object[] {name, 0});
        while (!queue.isEmpty()) {
            Object[] cur = queue.poll();
            String from = (String) cur[0];
            int depth = (int) cur[1];
            Map<String, Map<String, List<String>>> families = new LinkedHashMap<>();
            families.put("fallback-chains", regular);
            families.put("context-window-fallbacks", contextWindow);
            families.put("content-policy-fallbacks", contentPolicy);
            for (var f : families.entrySet()) {
                List<String> chain = lookup(f.getValue(), List.of(from));
                for (String target : chain.size() > maxFallbacks ? chain.subList(0, maxFallbacks) : chain) {
                    if (seen.add(norm(target))) {
                        Map<String, Object> hop = new LinkedHashMap<>();
                        hop.put("name", target);
                        hop.put("depth", depth + 1);
                        hop.put("from", from);
                        hop.put("via", f.getKey());
                        out.add(hop);
                        queue.add(new Object[] {target, depth + 1});
                    }
                }
            }
        }
        return out;
    }

    public int maxFallbacks() {
        return maxFallbacks;
    }

    /** Whether any chain at all is configured for this failure kind (used by the retry decision). */
    public boolean hasChain(LlmFailureKind kind, List<String> lookupKeys) {
        return !chainFor(kind, lookupKeys).isEmpty();
    }

    public boolean hasContextWindowChain(List<String> lookupKeys) {
        return !lookup(contextWindow, lookupKeys).isEmpty();
    }

    public boolean hasContentPolicyChain(List<String> lookupKeys) {
        return !lookup(contentPolicy, lookupKeys).isEmpty();
    }

    public boolean hasRegularChain(List<String> lookupKeys) {
        return !lookup(regular, lookupKeys).isEmpty();
    }

    /** Targets to try after a failure of {@code kind}, in order, truncated to {@code max-fallbacks}. */
    public List<String> chainFor(LlmFailureKind kind, List<String> lookupKeys) {
        if ((kind == LlmFailureKind.BAD_REQUEST && !fallbackOnBadRequest)
                || (kind == LlmFailureKind.UNSUPPORTED_PARAMS && !fallbackOnUnsupportedParams)) {
            return List.of();
        }
        List<String> chain = switch (kind) {
            case CONTEXT_WINDOW_EXCEEDED -> lookup(contextWindow, lookupKeys);
            case CONTENT_POLICY -> lookup(contentPolicy, lookupKeys);
            default -> lookup(regular, lookupKeys);
        };
        return chain.size() > maxFallbacks ? chain.subList(0, maxFallbacks) : chain;
    }

    private static String bare(String key) {
        int i = key.indexOf('/');
        return i >= 0 ? key.substring(i + 1) : key;
    }

    private static List<String> lookup(Map<String, List<String>> chains, List<String> keys) {
        for (String k : keys) {
            List<String> c = chains.get(norm(k));
            if (c != null && !c.isEmpty()) {
                return c;
            }
        }
        // provider-prefixed spellings: "openai/gpt-4o" matches a "gpt-4o" entry and vice versa
        for (String k : keys) {
            String nk = norm(k);
            String bare = bare(nk);
            for (Map.Entry<String, List<String>> e : chains.entrySet()) {
                if (DEFAULT_KEY.equals(e.getKey()) || e.getValue().isEmpty()) {
                    continue;
                }
                if (bare.equals(bare(e.getKey()))) {
                    return e.getValue();
                }
            }
        }
        List<String> star = chains.get(DEFAULT_KEY);
        return star != null ? star : List.of();
    }
}
