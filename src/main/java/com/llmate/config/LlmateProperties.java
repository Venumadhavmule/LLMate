package com.llmate.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Master configuration for LLMate.
 * All settings live under the {@code llmate.*} prefix in
 * application.properties.
 *
 * <h3>Full example:</h3>
 * 
 * <pre>
 * # Which providers to activate
 * llmate.providers.openai.enabled=true
 * llmate.providers.anthropic.enabled=true
 * llmate.providers.ollama.enabled=true
 *
 * # Routing
 * llmate.routing.default-provider=googlegenai
 * llmate.routing.default-model=gemini-2.5-flash-lite
 * llmate.routing.aliases.fast=googlegenai/gemini-2.5-flash-lite
 * llmate.routing.aliases.smart=anthropic/claude-3-5-sonnet-20241022
 * llmate.routing.aliases.local=ollama/llama3.2
 * llmate.routing.fallbacks[0]=googlegenai/gemini-2.5-flash-lite
 * llmate.routing.fallbacks[1]=ollama/llama3.2
 *
 * # Resilience
 * llmate.resilience.retry-max-attempts=3
 * llmate.resilience.retry-wait-duration=PT1S
 * </pre>
 */
@Component
@ConfigurationProperties(prefix = "llmate")
public class LlmateProperties {

    private final ProvidersConfig providers = new ProvidersConfig();
    private final RoutingConfig routing = new RoutingConfig();
    private final ResilienceConfig resilience = new ResilienceConfig();

    public ProvidersConfig getProviders() {
        return providers;
    }

    public RoutingConfig getRouting() {
        return routing;
    }

    public ResilienceConfig getResilience() {
        return resilience;
    }

    // ── Provider toggles ──────────────────────────────────────

    public static class ProvidersConfig {
        private final ProviderToggle openai = new ProviderToggle();
        private final ProviderToggle anthropic = new ProviderToggle();
        private final ProviderToggle ollama = new ProviderToggle();
        private final ProviderToggle mistral = new ProviderToggle();

        public ProviderToggle getOpenai() {
            return openai;
        }

        public ProviderToggle getAnthropic() {
            return anthropic;
        }

        public ProviderToggle getOllama() {
            return ollama;
        }

        public ProviderToggle getMistral() {
            return mistral;
        }
    }

    public static class ProviderToggle {
        private boolean enabled = false;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean v) {
            this.enabled = v;
        }
    }

    // ── Routing ───────────────────────────────────────────────

    public static class RoutingConfig {
        /** Provider to use when no other routing matches. */
        private String defaultProvider = "googlegenai";

        /** Model to use when no other routing matches. */
        private String defaultModel = "gemini-2.5-flash-lite";

        /**
         * Named model aliases.
         * Key = alias name (e.g. "fast"), Value = "provider/model" (e.g.
         * "googlegenai/gemini-2.5-flash-lite").
         */
        private Map<String, String> aliases = new HashMap<>();

        /**
         * Ordered fallback list. Each entry is "provider/model".
         * Tried in sequence when the primary provider is unavailable.
         */
        private List<String> fallbacks = new ArrayList<>();

        public String getDefaultProvider() {
            return defaultProvider;
        }

        public void setDefaultProvider(String v) {
            this.defaultProvider = v;
        }

        public String getDefaultModel() {
            return defaultModel;
        }

        public void setDefaultModel(String v) {
            this.defaultModel = v;
        }

        public Map<String, String> getAliases() {
            return aliases;
        }

        public void setAliases(Map<String, String> v) {
            this.aliases = v;
        }

        public List<String> getFallbacks() {
            return fallbacks;
        }

        public void setFallbacks(List<String> v) {
            this.fallbacks = v;
        }
    }

    // ── Resilience ────────────────────────────────────────────

    public static class ResilienceConfig {
        /** How many times to retry a failed provider call. */
        private int retryMaxAttempts = 3;

        /**
         * How long to wait between retries (ISO-8601 duration, e.g. PT1S = 1 second).
         */
        private Duration retryWaitDuration = Duration.ofSeconds(1);

        /** Enable the Resilience4j circuit breaker. */
        private boolean circuitBreakerEnabled = true;

        /** Failure rate (%) that trips the circuit breaker. */
        private float failureRateThreshold = 50f;

        /** How long the circuit stays open before attempting recovery (ISO-8601). */
        private Duration waitDurationInOpenState = Duration.ofSeconds(30);

        public int getRetryMaxAttempts() {
            return retryMaxAttempts;
        }

        public void setRetryMaxAttempts(int v) {
            this.retryMaxAttempts = v;
        }

        public Duration getRetryWaitDuration() {
            return retryWaitDuration;
        }

        public void setRetryWaitDuration(Duration v) {
            this.retryWaitDuration = v;
        }

        public boolean isCircuitBreakerEnabled() {
            return circuitBreakerEnabled;
        }

        public void setCircuitBreakerEnabled(boolean v) {
            this.circuitBreakerEnabled = v;
        }

        public float getFailureRateThreshold() {
            return failureRateThreshold;
        }

        public void setFailureRateThreshold(float v) {
            this.failureRateThreshold = v;
        }

        public Duration getWaitDurationInOpenState() {
            return waitDurationInOpenState;
        }

        public void setWaitDurationInOpenState(Duration v) {
            this.waitDurationInOpenState = v;
        }
    }
}
