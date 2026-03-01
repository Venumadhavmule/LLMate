package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmNoProviderFoundException;
import com.llmate.model.LlmChatRequest;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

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

    public LlmRouter(ProviderRegistry registry, LlmateProperties props) {
        this.registry = registry;
        this.props = props;
    }

    public ProviderResolution resolve(LlmChatRequest request) {
        String provider = request.getProvider();
        String model = request.getModel();

        // ── Normalize Google provider and model prefixes explicitly ──
        if ("google".equalsIgnoreCase(provider)) {
            provider = "googlegenai";
        }
        if (model != null && model.toLowerCase().startsWith("google/")) {
            model = model.substring("google/".length());
            if (provider == null) {
                provider = "googlegenai";
            }
        }

        // ── Smart Auto-Detection: Deduce provider from model name if not explicitly
        // set ──
        if (model != null && provider == null && !model.contains("/")) {
            String lowerModel = model.toLowerCase();
            if (lowerModel.contains("gpt") || lowerModel.contains("dall-e") || lowerModel.contains("tts")
                    || lowerModel.contains("whisper") || lowerModel.contains("text-embedding")
                    || lowerModel.contains("omni")) {
                provider = "openai";
            } else if (lowerModel.contains("claude")) {
                provider = "anthropic";
            } else if (lowerModel.contains("gemini")) {
                provider = "googlegenai";
            } else if (lowerModel.contains("mixtral") || lowerModel.contains("mistral")
                    || lowerModel.contains("codestral")) {
                provider = "mistral";
            } else if (lowerModel.contains("deepseek")) {
                provider = "deepseek";
            } else if (lowerModel.contains("sonar")) {
                provider = "perplexity";
            } else if (lowerModel.contains("nemotron")) {
                provider = "nvidia";
            }
        }

        // ── Smart Auto-Detection: Deduce provider from model name if not explicitly
        // set ──
        if (model != null && provider == null && !model.contains("/")) {
            String lowerModel = model.toLowerCase();
            if (lowerModel.contains("gpt") || lowerModel.contains("dall-e") || lowerModel.contains("tts")
                    || lowerModel.contains("whisper") || lowerModel.contains("text-embedding")
                    || lowerModel.contains("omni")) {
                provider = "openai";
            } else if (lowerModel.contains("claude")) {
                provider = "anthropic";
            } else if (lowerModel.contains("gemini")) {
                provider = "googlegenai";
            } else if (lowerModel.contains("mixtral") || lowerModel.contains("mistral")
                    || lowerModel.contains("codestral")) {
                provider = "mistral";
            } else if (lowerModel.contains("deepseek")) {
                provider = "deepseek";
            } else if (lowerModel.contains("sonar")) {
                provider = "perplexity";
            } else if (lowerModel.contains("nemotron")) {
                provider = "nvidia";
            }
        }

        // ── Step 1: LiteLLM-style "provider/model" shorthand ──────
        if (model != null && provider == null) {
            if (model.contains("/")) {
                String[] parts = model.split("/", 2);
                provider = parts[0];
                model = parts[1];
                log.debug("Router [shorthand]: '{}' → provider={} model={}", request.getModel(), provider, model);
            } else {
                // E.g. `model: "googlegenai"` was passed, assume the user wants that provider's
                // default model
                Optional<LlmProviderAdapter> adapter = registry.find(model);
                if (adapter.isPresent()) {
                    provider = model;
                    model = switch (provider) {
                        case "openai" -> "gpt-4o-mini";
                        case "anthropic" -> "claude-3-5-sonnet-20241022";
                        case "googlegenai" -> "gemini-2.5-flash-lite";
                        case "ollama" -> "llama3.2";
                        case "mistral" -> "mistral-small-latest";
                        default -> "default-model";
                    };
                    log.debug("Router [implicit provider]: '{}' → provider={} auto-model={}", request.getModel(),
                            provider, model);
                }
            }
        }

        // ── Step 2: Named alias resolution ────────────────────────
        Map<String, String> aliases = props.getRouting().getAliases();
        String originalModel = request.getModel();
        if (originalModel != null && aliases.containsKey(originalModel) && provider == null) {
            String target = aliases.get(originalModel);
            if (target != null && target.contains("/")) {
                String[] parts = target.split("/", 2);
                provider = parts[0];
                model = parts[1];
                log.debug("Router [alias]: '{}' → {}/{}", originalModel, provider, model);
            }
        }

        // ── Step 3: Explicit provider + model lookup ───────────────
        if (provider != null && model != null) {
            Optional<LlmProviderAdapter> adapter = registry.find(provider);
            if (adapter.isPresent()) {
                log.debug("Router [explicit]: → {}/{}", provider, model);
                return new ProviderResolution(adapter.get(), provider, model);
            }
            log.warn("Router: provider '{}' not registered or not enabled — trying fallbacks", provider);
        }

        // ── Step 4: Fallback chain ─────────────────────────────────
        for (String entry : props.getRouting().getFallbacks()) {
            if (entry == null || !entry.contains("/"))
                continue;
            String[] parts = entry.split("/", 2);
            String fbProvider = parts[0];
            String fbModel = parts[1];
            Optional<LlmProviderAdapter> adapter = registry.find(fbProvider);
            if (adapter.isPresent() && adapter.get().isAvailable()) {
                log.debug("Router [fallback]: using {}/{}", fbProvider, fbModel);
                return new ProviderResolution(adapter.get(), fbProvider, fbModel);
            }
        }

        // ── Step 5: Global default ─────────────────────────────────
        String defProvider = props.getRouting().getDefaultProvider();
        String defModel = props.getRouting().getDefaultModel();
        if (defProvider != null && defModel != null) {
            Optional<LlmProviderAdapter> adapter = registry.find(defProvider);
            if (adapter.isPresent()) {
                log.debug("Router [default]: using {}/{}", defProvider, defModel);
                return new ProviderResolution(adapter.get(), defProvider, defModel);
            }
        }

        // ── Nothing matched ────────────────────────────────────────
        throw new LlmNoProviderFoundException(request.getProvider(), request.getModel());
    }
}
