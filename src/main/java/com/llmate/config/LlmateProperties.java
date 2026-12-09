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
    private final TestingConfig testing = new TestingConfig();

    public ProvidersConfig getProviders() {
        return providers;
    }

    public RoutingConfig getRouting() {
        return routing;
    }

    public TestingConfig getTesting() {
        return testing;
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

        /**
         * Per-group fallback chains. Key = requested model name (alias, "provider/model" or bare
         * model) or {@code *} for the default chain. Values are alias names or "provider/model".
         * The legacy flat {@link #fallbacks} list is appended to the {@code *} chain.
         */
        private Map<String, List<String>> fallbackChains = new HashMap<>();
        /** Chains used only when the failure is a context-window overflow. */
        private Map<String, List<String>> contextWindowFallbacks = new HashMap<>();
        /** Chains used only when the failure is a content-policy violation. */
        private Map<String, List<String>> contentPolicyFallbacks = new HashMap<>();
        /** Maximum number of fallback targets tried for one request. */
        private int maxFallbacks = 5;
        /** Whether a plain bad request (HTTP 400/413/422) may still fall back to the next target. */
        private boolean fallbackOnBadRequest = true;
        /**
         * Streams: continue on the next target even after text was already sent to the client
         * (the partial text is passed to the next target as an assistant prefix).
         */
        private boolean midStreamFallback = false;
        /**
         * Context window (max input tokens) per model, keyed by bare model name or {@code provider/model}.
         * A request whose estimated prompt size is far above the window is not sent (pre-call check).
         */
        private Map<String, Integer> maxInputTokens = new HashMap<>();
        /** The estimate is chars/4, so only a prompt above window x tolerance is rejected. 0 disables the check. */
        private double contextWindowTolerance = 2.0;
        /** Retry policy (see {@link RetryConfig}). */
        private RetryConfig retry = new RetryConfig();
        /** Cooldown of failing fallback targets (see {@link CooldownConfig}). */
        private CooldownConfig cooldown = new CooldownConfig();
        /** Default model per provider when only a provider id is given. Overrides the built-in table. */
        private Map<String, String> providerDefaultModels = defaultProviderModels();

        /** Built-in defaults; override or extend with llmate.routing.provider-default-models.&lt;id&gt;. */
        private static Map<String, String> defaultProviderModels() {
            Map<String, String> m = new HashMap<>();
            m.put("openai", "gpt-4o-mini");
            m.put("anthropic", "claude-sonnet-5-5");
            m.put("googlegenai", "gemini-2.5-flash-lite");
            m.put("ollama", "llama3.2");
            m.put("mistral", "mistral-small-latest");
            return m;
        }
        /**
         * Guess the provider from the model name ("gpt-4o" -> openai) when none is given.
         */
        private boolean autoDetectProvider = true;
        /**
         * Strict resolution: an unknown or disabled provider raises LLM_PROVIDER_NOT_FOUND
         * instead of silently being rerouted to a fallback or the default.
         */
        private boolean strictResolution = false;

        public Map<String, List<String>> getFallbackChains() { return fallbackChains; }
        public void setFallbackChains(Map<String, List<String>> v) { this.fallbackChains = v; }
        public Map<String, List<String>> getContextWindowFallbacks() { return contextWindowFallbacks; }
        public void setContextWindowFallbacks(Map<String, List<String>> v) { this.contextWindowFallbacks = v; }
        public Map<String, List<String>> getContentPolicyFallbacks() { return contentPolicyFallbacks; }
        public void setContentPolicyFallbacks(Map<String, List<String>> v) { this.contentPolicyFallbacks = v; }
        public int getMaxFallbacks() { return maxFallbacks; }
        public void setMaxFallbacks(int v) { this.maxFallbacks = v; }
        public boolean isFallbackOnBadRequest() { return fallbackOnBadRequest; }
        public void setFallbackOnBadRequest(boolean v) { this.fallbackOnBadRequest = v; }
        public boolean isMidStreamFallback() { return midStreamFallback; }
        public void setMidStreamFallback(boolean v) { this.midStreamFallback = v; }
        public Map<String, Integer> getMaxInputTokens() { return maxInputTokens; }
        public void setMaxInputTokens(Map<String, Integer> v) { this.maxInputTokens = v; }
        public double getContextWindowTolerance() { return contextWindowTolerance; }
        public void setContextWindowTolerance(double v) { this.contextWindowTolerance = v; }
        public CooldownConfig getCooldown() { return cooldown; }
        public void setCooldown(CooldownConfig v) { this.cooldown = v; }
        public RetryConfig getRetry() { return retry; }
        public void setRetry(RetryConfig v) { this.retry = v; }
        public Map<String, String> getProviderDefaultModels() { return providerDefaultModels; }
        public void setProviderDefaultModels(Map<String, String> v) { this.providerDefaultModels = v; }
        public boolean isAutoDetectProvider() { return autoDetectProvider; }
        public void setAutoDetectProvider(boolean v) { this.autoDetectProvider = v; }
        public boolean isStrictResolution() { return strictResolution; }
        public void setStrictResolution(boolean v) { this.strictResolution = v; }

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

    /** Cooldown of failing targets (LiteLLM {@code cooldown_time}, {@code allowed_fails}). */
    public static class CooldownConfig {
        /** Off by default. When on, a failing target is skipped as a fallback for {@link #time}. */
        private boolean enabled = false;
        /** Failures tolerated inside the window before cooling down (a 429 cools down at once). */
        private int allowedFails = 3;
        /** Default cooldown and failure-counting window. */
        private java.time.Duration time = java.time.Duration.ofSeconds(5);
        /** Upper bound when the provider's Retry-After is honoured. */
        private java.time.Duration maxTime = java.time.Duration.ofMinutes(5);
        /** Per failure kind override of {@link #allowedFails} (LiteLLM {@code AllowedFailsPolicy}), key = kebab-case kind, e.g. {@code service-unavailable=1}. */
        private Map<String, Integer> perErrorAllowedFails = new HashMap<>();

        /** Failure ratio inside the current minute that cools a target down (LiteLLM: 0.5). 0 disables the rule. */
        private double failureRatio = 0.5;
        /** Minimum requests in the current minute before {@link #failureRatio} applies (LiteLLM: 5). */
        private int ratioMinRequests = 5;

        public double getFailureRatio() { return failureRatio; }
        public void setFailureRatio(double v) { this.failureRatio = v; }
        public int getRatioMinRequests() { return ratioMinRequests; }
        public void setRatioMinRequests(int v) { this.ratioMinRequests = v; }
        public Map<String, Integer> getPerErrorAllowedFails() { return perErrorAllowedFails; }
        public void setPerErrorAllowedFails(Map<String, Integer> v) { this.perErrorAllowedFails = v; }
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { this.enabled = v; }
        public int getAllowedFails() { return allowedFails; }
        public void setAllowedFails(int v) { this.allowedFails = v; }
        public java.time.Duration getTime() { return time; }
        public void setTime(java.time.Duration v) { this.time = v; }
        public java.time.Duration getMaxTime() { return maxTime; }
        public void setMaxTime(java.time.Duration v) { this.maxTime = v; }
    }

    // ── Retry policy (router level) ────────────────────────────
    /**
     * Retry policy owned by the router (mirrors LiteLLM {@code num_retries}, {@code RetryPolicy},
     * {@code model_group_retry_policy}, {@code retry_after}).
     */
    public static class RetryConfig {
        /** Retries after the first attempt. {@code null} = derive from resilience.retry-max-attempts - 1, else 2. */
        private Integer numRetries;
        /** Retries per failure kind, key = kebab-case kind, e.g. {@code rate-limit=3}, {@code default=1}. */
        private Map<String, Integer> perError = new HashMap<>();
        /** Per requested-model-group overrides of {@link #perError}. */
        private Map<String, Map<String, Integer>> perGroup = new HashMap<>();
        /** Minimum wait before a retry. */
        private Duration retryAfter = Duration.ZERO;
        /** First exponential backoff step. */
        private Duration initialDelay = Duration.ofMillis(500);
        /** Backoff cap. */
        private Duration maxDelay = Duration.ofSeconds(8);
        /** Random jitter added to every wait (0..jitter). */
        private Duration jitter = Duration.ofMillis(750);
        /** Largest provider Retry-After that is honoured. */
        private Duration maxRetryAfter = Duration.ofSeconds(60);

        public Integer getNumRetries() { return numRetries; }
        public void setNumRetries(Integer v) { this.numRetries = v; }
        public Map<String, Integer> getPerError() { return perError; }
        public void setPerError(Map<String, Integer> v) { this.perError = v; }
        public Map<String, Map<String, Integer>> getPerGroup() { return perGroup; }
        public void setPerGroup(Map<String, Map<String, Integer>> v) { this.perGroup = v; }
        public Duration getRetryAfter() { return retryAfter; }
        public void setRetryAfter(Duration v) { this.retryAfter = v; }
        public Duration getInitialDelay() { return initialDelay; }
        public void setInitialDelay(Duration v) { this.initialDelay = v; }
        public Duration getMaxDelay() { return maxDelay; }
        public void setMaxDelay(Duration v) { this.maxDelay = v; }
        public Duration getJitter() { return jitter; }
        public void setJitter(Duration v) { this.jitter = v; }
        public Duration getMaxRetryAfter() { return maxRetryAfter; }
        public void setMaxRetryAfter(Duration v) { this.maxRetryAfter = v; }
    }

    // ── Testing ────────────────────────────────────────────────
    public static class TestingConfig {
        /** Allow {@code providerOptions.mock_failure} to inject failures without calling a provider. */
        private boolean mocksEnabled = false;

        public boolean isMocksEnabled() { return mocksEnabled; }
        public void setMocksEnabled(boolean v) { this.mocksEnabled = v; }
    }

    // ── Resilience ────────────────────────────────────────────

    public static class ResilienceConfig {
        /**
         * Legacy: total attempts. Used only when {@code llmate.routing.retry.num-retries} is unset
         * (num-retries = this - 1). The circuit-breaker settings were removed: they were never wired.
         */
        private int retryMaxAttempts = 3;

        /**
         * Legacy and unused: the router now backs off exponentially (see llmate.routing.retry.*).
         */
        private Duration retryWaitDuration = Duration.ofSeconds(1);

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
    }
}
