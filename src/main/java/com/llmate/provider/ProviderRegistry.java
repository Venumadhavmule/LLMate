package com.llmate.provider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Central registry of all active {@link LlmProviderAdapter} instances.
 *
 * <p>
 * Spring auto-injects every bean implementing {@link LlmProviderAdapter}.
 * No manual registration needed — just annotate your adapter with
 * {@code @Component}.
 *
 * <p>
 * Adapters can be added dynamically at runtime via
 * {@link #register(LlmProviderAdapter)}.
 */
@Component
public class ProviderRegistry {

    private static final Logger log = LoggerFactory.getLogger(ProviderRegistry.class);

    private final Map<String, LlmProviderAdapter> adapters = new ConcurrentHashMap<>();

    /**
     * Spring collects all {@link LlmProviderAdapter} beans and injects them here.
     */
    public ProviderRegistry(List<LlmProviderAdapter> adapters) {
        if (adapters.isEmpty()) {
            log.warn("""
                    +==============================================================+
                    |  LLMate WARNING: No provider adapters registered!             |
                    |  Enable at least one provider in application.properties:      |
                    |    llmate.providers.openai.enabled=true                       |
                    |    llmate.providers.anthropic.enabled=true                    |
                    |    llmate.providers.ollama.enabled=true                       |
                    +==============================================================+
                    """);
        }

        adapters.forEach(adapter -> {
            this.adapters.put(key(adapter.providerId()), adapter);
            log.info("LLMate [OK] Registered provider: [{}] {} | capabilities: {}",
                    adapter.providerId(),
                    adapter.displayName(),
                    adapter.capabilities());
        });
    }

    /** Find an adapter by its provider ID. */
    public Optional<LlmProviderAdapter> find(String providerId) {
        if (providerId == null)
            return Optional.empty();
        return Optional.ofNullable(providerId == null ? null : adapters.get(key(providerId)));
    }

    /** Returns all registered adapters. */
    public Collection<LlmProviderAdapter> all() {
        return Collections.unmodifiableCollection(adapters.values());
    }

    /** True if an adapter is registered for this provider ID. */
    public boolean contains(String providerId) {
        return providerId != null && adapters.containsKey(key(providerId));
    }

    /**
     * Register a new adapter at runtime.
     * Useful for dynamically loaded providers or testing.
     */
    public void register(LlmProviderAdapter adapter) {
        adapters.put(key(adapter.providerId()), adapter);
        log.info("LLMate [OK] Dynamically registered provider: [{}]", adapter.providerId());
    }

    /** Count of registered providers. */
    public int size() {
        return adapters.size();
    }

    /** Count of currently available (healthy) providers. */
    public long availableCount() {
        return adapters.values().stream().filter(LlmProviderAdapter::isAvailable).count();
    }

    /** Provider ids are matched case-insensitively ("OpenAI" == "openai"). */
    private static String key(String providerId) {
        return providerId.toLowerCase(java.util.Locale.ROOT);
    }
}
