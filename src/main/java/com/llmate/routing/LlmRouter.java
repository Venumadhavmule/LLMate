package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmNoProviderFoundException;
import com.llmate.model.LlmChatRequest;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.llmate.exception.LlmFailureKind;
import java.util.ArrayList;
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

    public LlmRouter(ProviderRegistry registry, LlmateProperties props) {
        this.registry = registry;
        this.props = props;
        this.fallbackChains = new FallbackChains(props);
    }

    /** Logs malformed chain entries at startup; with {@code strict-resolution=true} refuses to start. */
    @jakarta.annotation.PostConstruct
    void validateAtStartup() {
        List<String> problems = validateChains();
        problems.forEach(p -> log.warn("LLMate routing config: {}", p));
        if (!problems.isEmpty() && props.getRouting().isStrictResolution()) {
            throw new IllegalStateException("Invalid fallback chains: " + problems);
        }
    }

    public FallbackChains fallbackChains() {
        return fallbackChains;
    }

    public ProviderResolution resolve(LlmChatRequest request) {
        return resolve(request.getProvider(), request.getModel());
    }

    /** Resolution on the (provider, model) pair alone: shared by chat and the non-chat endpoints. */
    public ProviderResolution resolve(String requestedProvider, String requestedModel) {
        String provider = requestedProvider == null || requestedProvider.isBlank() ? null
                : requestedProvider.trim().toLowerCase(Locale.ROOT);
        String model = requestedModel == null || requestedModel.isBlank() ? null : requestedModel;
        LlmateProperties.RoutingConfig routing = props.getRouting();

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
            String target = findAlias(routing.getAliases(), requestedModel);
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
            if (r.isPresent() && r.get().adapter().isAvailable()) {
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
        if (entry == null || entry.isBlank()) {
            return Optional.empty();
        }
        String target = entry.trim();
        if (!target.contains("/")) {
            String alias = findAlias(props.getRouting().getAliases(), target);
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

    /** Dry run: what the router would do for this request, without calling any provider. */
    public Map<String, Object> explain(LlmChatRequest request) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requested", Map.of(
                "provider", String.valueOf(request.getProvider()),
                "model", String.valueOf(request.getModel())));
        try {
            ProviderResolution r = resolve(request);
            out.put("resolved", r.describe());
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
                if (adapter.isAvailable()) {
                    resolutions.add(new ProviderResolution(adapter, fbProvider, fbModel));
                }
            });
        }
        return resolutions;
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
