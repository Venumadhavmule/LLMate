package com.llmate.config;

import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderRegistry;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Exposes LLMate provider status at {@code GET /actuator/health}.
 *
 * <p>Example response:
 * <pre>
 * {
 *   "status": "UP",
 *   "components": {
 *     "llmate": {
 *       "status": "UP",
 *       "details": {
 *         "openai":    "UP",
 *         "anthropic": "UP",
 *         "ollama":    "DOWN",
 *         "registeredProviders": 3,
 *         "availableProviders": 2
 *       }
 *     }
 *   }
 * }
 * </pre>
 *
 * <p>Enable full detail in application.properties:
 * <pre>
 * management.endpoint.health.show-details=always
 * management.endpoint.health.show-components=always
 * </pre>
 */
@Component("llmate")
public class LlmateHealthIndicator implements HealthIndicator {

    private final ProviderRegistry registry;
    private final org.springframework.beans.factory.ObjectProvider<com.llmate.gateway.LlmGateway> gateway;

    public LlmateHealthIndicator(ProviderRegistry registry,
                                 org.springframework.beans.factory.ObjectProvider<com.llmate.gateway.LlmGateway> gateway) {
        this.registry = registry;
        this.gateway = gateway;
    }

    @Override
    public Health health() {
        if (registry.all().isEmpty()) {
            return Health.down()
                .withDetail("error",   "No providers registered")
                .withDetail("hint",    "Enable at least one provider in application.properties")
                .withDetail("example", "llmate.providers.openai.enabled=true")
                .build();
        }

        Map<String, Object> details = new LinkedHashMap<>();
        boolean anyUp = false;

        com.llmate.gateway.LlmGateway gw0 = gateway.getIfAvailable();
        for (LlmProviderAdapter adapter : registry.all()) {
            boolean available = gw0 != null ? gw0.cooldowns().isAvailable(adapter) : adapter.isAvailable();
            details.put(adapter.providerId(), available ? "UP" : "DOWN");
            if (available) anyUp = true;
        }

        com.llmate.gateway.LlmGateway gw = gateway.getIfAvailable();
        if (gw != null && gw.cooldowns().enabled()) {
            Map<String, String> cooling = new LinkedHashMap<>();
            gw.cooldowns().active().forEach((k, d) -> cooling.put(k, d.toMillis() + " ms left"));
            details.put("coolingDown", cooling);
        }

        details.put("registeredProviders", registry.size());
        details.put("availableProviders",  gw0 != null
                ? registry.all().stream().filter(gw0.cooldowns()::isAvailable).count()
                : registry.availableCount());

        return (anyUp ? Health.up() : Health.down())
            .withDetails(details)
            .build();
    }
}
