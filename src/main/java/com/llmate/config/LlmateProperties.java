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
@ConfigurationProperties(prefix = "llmate", ignoreUnknownFields = false)
public class LlmateProperties {

    private final ProvidersConfig providers = new ProvidersConfig();
    private final RoutingConfig routing = new RoutingConfig();
    private final ResilienceConfig resilience = new ResilienceConfig();
    private final TestingConfig testing = new TestingConfig();
    private final CacheConfig cache = new CacheConfig();
    private final StoreConfig store = new StoreConfig();
    private final OpenAiPassthroughConfig openaiPassthrough = new OpenAiPassthroughConfig();
    private final McpConfig mcp = new McpConfig();
    private List<ModelEntry> modelList = new ArrayList<>();
    /** Shared credential blocks ({@code llmate.credentials.<name>.api-key / base-url}) a model-list entry names with {@code credential-name}. */
    private Map<String, Credential> credentials = new HashMap<>();

    public Map<String, Credential> getCredentials() { return credentials; }
    public void setCredentials(Map<String, Credential> v) { this.credentials = v == null ? new HashMap<>() : v; }

    public static class Credential {
        private String apiKey;
        private String baseUrl;
        public String getApiKey() { return apiKey; }
        public void setApiKey(String v) { this.apiKey = v; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String v) { this.baseUrl = v; }
    }

    public List<ModelEntry> getModelList() {
        return modelList;
    }

    public void setModelList(List<ModelEntry> v) {
        this.modelList = v == null ? new ArrayList<>() : v;
    }

    /**
     * One deployment of a model group ({@code llmate.model-list[n]}, LiteLLM {@code model_list}). Several entries
     * with the same {@code name} form a group the router balances (weighted random) and fails over across.
     */
    /** Client-credentials settings of an Entra ID deployment ({@code azure-ad.*}). */
    public static class AzureAd {
        private String tenantId;
        private String clientId;
        private String clientSecret;
        /** Authority root, default {@code https://login.microsoftonline.com}. */
        private String loginUrl;
        public String getTenantId() { return tenantId; }
        public void setTenantId(String v) { this.tenantId = v; }
        public String getClientId() { return clientId; }
        public void setClientId(String v) { this.clientId = v; }
        public String getClientSecret() { return clientSecret; }
        public void setClientSecret(String v) { this.clientSecret = v; }
        public String getLoginUrl() { return loginUrl; }
        public void setLoginUrl(String v) { this.loginUrl = v; }
    }

    public static class ModelEntry {
        private String name;
        private String id;
        private String provider = "openai-compatible";
        private String model;
        private String apiKey;
        private String baseUrl;
        /** API version sent as the {@code api-version} query parameter of an {@code azure-openai} deployment (LiteLLM {@code api_version}). */
        private String apiVersion;
        /** OpenAI organization id, sent as {@code OpenAI-Organization} (LiteLLM {@code organization}). */
        private String organization;
        public String getApiVersion() { return apiVersion; }
        public void setApiVersion(String v) { this.apiVersion = v; }
        public String getOrganization() { return organization; }
        public void setOrganization(String v) { this.organization = v; }
        /** Azure Entra ID bearer token, sent instead of {@code api-key} (LiteLLM {@code azure_ad_token}). */
        private String azureAdToken;
        public String getAzureAdToken() { return azureAdToken; }
        public void setAzureAdToken(String v) { this.azureAdToken = v; }
        /** Azure Entra ID client-credentials options (LiteLLM {@code azure_ad_token_provider}); used when no static token is set. */
        private AzureAd azureAd;
        public AzureAd getAzureAd() { return azureAd; }
        public void setAzureAd(AzureAd v) { this.azureAd = v; }
        /** Spend cap of this deployment per {@code budget-duration} (LiteLLM {@code max_budget}); over it the deployment is skipped. */
        private Double maxBudget;
        private java.time.Duration budgetDuration;
        public Double getMaxBudget() { return maxBudget; }
        public void setMaxBudget(Double v) { this.maxBudget = v; }
        public java.time.Duration getBudgetDuration() { return budgetDuration; }
        public void setBudgetDuration(java.time.Duration v) { this.budgetDuration = v; }
        /** Name of a {@code llmate.credentials} block giving {@code api-key} / {@code base-url} not set on the entry (LiteLLM {@code litellm_credential_name}). */
        private String credentialName;
        public String getCredentialName() { return credentialName; }
        public void setCredentialName(String v) { this.credentialName = v; }
        /** Pick weight; unset: {@code rpm}, else {@code tpm}, else 1 (LiteLLM simple-shuffle). */
        private Double weight;
        /** Priority tier (lower first, LiteLLM {@code order}); a tier is used only while an earlier one has no usable deployment. */
        private int order = 1;
        /** Soft cap on in-flight requests of this deployment (0 = unlimited); a saturated one is skipped while others are free. */
        private int maxParallelRequests = 0;
        /** Soft per-minute request / token caps (0 = unlimited), counted in this process. */
        private int rpm = 0;
        private int tpm = 0;
        /** Further soft caps (0 = unlimited): input / output tokens per minute (cached prompt tokens excluded), requests / tokens per day. Counted in this process. */
        private int itpm = 0;
        private int otpm = 0;
        private int rpd = 0;
        private int tpd = 0;
        public int getItpm() { return itpm; }
        public void setItpm(int v) { this.itpm = v; }
        public int getOtpm() { return otpm; }
        public void setOtpm(int v) { this.otpm = v; }
        public int getRpd() { return rpd; }
        public void setRpd(int v) { this.rpd = v; }
        public int getTpd() { return tpd; }
        public void setTpd(int v) { this.tpd = v; }
        /** Cooldown length after a failure of this deployment (LiteLLM {@code cooldown_time}); null = Retry-After, else the router default. */
        private java.time.Duration cooldownTime;
        /** Tags for request tag routing (LiteLLM {@code tags}); the tag {@code default} marks the catch-all deployments. */
        private java.util.Set<String> tags = new java.util.LinkedHashSet<>();

        /** Regexes a request tag must fully match to reach this deployment (LiteLLM {@code tag_regex}), in addition to {@code tags}. */
        private java.util.List<String> tagRegex = new java.util.ArrayList<>();
        public java.util.List<String> getTagRegex() { return tagRegex; }
        public void setTagRegex(java.util.List<String> v) { this.tagRegex = v == null ? new java.util.ArrayList<>() : v; }
        public java.util.Set<String> getTags() { return tags; }
        public void setTags(java.util.Set<String> v) { this.tags = v == null ? new java.util.LinkedHashSet<>() : v; }
        /** LiteLLM {@code model_info.enable_tag_filtering}: {@code false} turns tag routing off for the whole model group; unset keeps it on. */
        private Boolean enableTagFiltering;
        public Boolean getEnableTagFiltering() { return enableTagFiltering; }
        public void setEnableTagFiltering(Boolean v) { this.enableTagFiltering = v; }
        /** LiteLLM {@code model_info.allow_fail_open}: when the tags leave no deployment of the group, untagged deployments take the request. */
        private boolean allowFailOpen = false;
        public boolean isAllowFailOpen() { return allowFailOpen; }
        public void setAllowFailOpen(boolean v) { this.allowFailOpen = v; }
        public String getName() { return name; }
        public void setName(String v) { this.name = v; }
        public String getId() { return id; }
        public void setId(String v) { this.id = v; }
        public String getProvider() { return provider; }
        public void setProvider(String v) { this.provider = v; }
        public String getModel() { return model; }
        public void setModel(String v) { this.model = v; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String v) { this.apiKey = v; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String v) { this.baseUrl = v; }
        public Double getWeight() { return weight; }
        public void setWeight(Double v) { this.weight = v; }
        public int getOrder() { return order; }
        public void setOrder(int v) { this.order = v; }
        public int getRpm() { return rpm; }
        public void setRpm(int v) { this.rpm = v; }
        public int getTpm() { return tpm; }
        public void setTpm(int v) { this.tpm = v; }
        /** Blended price per million tokens (any currency unit); used by the {@code cost-based-routing} strategy. */
        private Double costPerMillionTokens;
        public Double getCostPerMillionTokens() { return costPerMillionTokens; }
        public void setCostPerMillionTokens(Double v) { this.costPerMillionTokens = v; }
        public java.time.Duration getCooldownTime() { return cooldownTime; }
        public void setCooldownTime(java.time.Duration v) { this.cooldownTime = v; }
        /** Per-deployment call timeout / first-chunk timeout (LiteLLM {@code litellm_params.timeout}, {@code stream_timeout}); request values win. */
        private java.time.Duration timeout;
        private java.time.Duration streamTimeout;
        public java.time.Duration getTimeout() { return timeout; }
        public void setTimeout(java.time.Duration v) { this.timeout = v; }
        public java.time.Duration getStreamTimeout() { return streamTimeout; }
        public void setStreamTimeout(java.time.Duration v) { this.streamTimeout = v; }
        /** Maximum gap between two stream chunks on this deployment (LiteLLM {@code stream_idle_timeout}); request value wins. */
        private java.time.Duration streamIdleTimeout;
        public java.time.Duration getStreamIdleTimeout() { return streamIdleTimeout; }
        public void setStreamIdleTimeout(java.time.Duration v) { this.streamIdleTimeout = v; }
        /** Context window of this deployment, overriding the catalogue (LiteLLM {@code model_info.max_input_tokens}). */
        private Integer maxInputTokens;
        /** Catalogue key ({@code provider/model} or bare model) describing this deployment when its upstream model name is private. */
        private String modelInfoKey;
        /** Endpoints this deployment serves (LiteLLM {@code supported_endpoints}): chat, embeddings, image, transcription, tts, moderation. Empty = all. */
        private java.util.Set<String> supportedEndpoints = new java.util.LinkedHashSet<>();
        public java.util.Set<String> getSupportedEndpoints() { return supportedEndpoints; }
        public void setSupportedEndpoints(java.util.Set<String> v) { this.supportedEndpoints = v; }
        /** {@code false}: never probe this deployment in the background health check (LiteLLM {@code health_check: false}). */
        private Boolean healthCheck;
        /** Drop the request parameters this deployment does not support instead of failing (LiteLLM {@code drop_params}); unset = the router default. */
        private Boolean dropParams;
        public Boolean getDropParams() { return dropParams; }
        public void setDropParams(Boolean v) { this.dropParams = v; }
        public Boolean getHealthCheck() { return healthCheck; }
        public void setHealthCheck(Boolean v) { this.healthCheck = v; }
        /** Capability overrides of the catalogue flags (LiteLLM {@code model_info.supports_vision / supports_function_calling / supports_response_schema}). */
        private Boolean supportsVision;
        private Boolean supportsTools;
        private Boolean supportsJson;
        public Boolean getSupportsVision() { return supportsVision; }
        public void setSupportsVision(Boolean v) { this.supportsVision = v; }
        public Boolean getSupportsTools() { return supportsTools; }
        public void setSupportsTools(Boolean v) { this.supportsTools = v; }
        /** Overrides of the catalogue's audio-input and reasoning flags ({@code supports_audio_input}, {@code supports_reasoning}). */
        private Boolean supportsAudioInput;
        /** Override of the catalogue's video-input flag ({@code supports_video_input}): false refuses requests with video parts. */
        private Boolean supportsVideoInput;
        public Boolean getSupportsVideoInput() { return supportsVideoInput; }
        public void setSupportsVideoInput(Boolean v) { this.supportsVideoInput = v; }
        private Boolean supportsReasoning;
        /** Header name (LiteLLM {@code provider_affinity_header}, e.g. {@code x-session-affinity}) that carries the request's {@code session_id} to this deployment's upstream (OpenAI and OpenAI-compatible types). */
        private String providerAffinityHeader;
        public String getProviderAffinityHeader() { return providerAffinityHeader; }
        public void setProviderAffinityHeader(String v) { this.providerAffinityHeader = v; }
        public Boolean getSupportsAudioInput() { return supportsAudioInput; }
        public void setSupportsAudioInput(Boolean v) { this.supportsAudioInput = v; }
        public Boolean getSupportsReasoning() { return supportsReasoning; }
        public void setSupportsReasoning(Boolean v) { this.supportsReasoning = v; }
        public Boolean getSupportsJson() { return supportsJson; }
        public void setSupportsJson(Boolean v) { this.supportsJson = v; }
        /** {@code false}: this deployment cannot continue a partial answer as an assistant prefix (LiteLLM {@code supports_assistant_prefill}); a mid-stream fallback skips it. Unset = allowed. */
        private Boolean supportsAssistantPrefill;
        public Boolean getSupportsAssistantPrefill() { return supportsAssistantPrefill; }
        public void setSupportsAssistantPrefill(Boolean v) { this.supportsAssistantPrefill = v; }
        /** Largest number of inputs one embedding call may carry on this deployment (LiteLLM {@code max_batch_size}); a larger batch skips it. Unset = no limit. */
        private Integer maxBatchSize;
        public Integer getMaxBatchSize() { return maxBatchSize; }
        public void setMaxBatchSize(Integer v) { this.maxBatchSize = v; }
        /** Region of this deployment (LiteLLM {@code litellm_params.region_name}). A request naming {@code providerOptions.allowed_model_region} keeps only deployments whose region equals it; a deployment without a region is dropped by such a request. Unset = no region. */
        private String region;
        public String getRegion() { return region; }
        public void setRegion(String v) { this.region = v; }
        public Integer getMaxInputTokens() { return maxInputTokens; }
        public void setMaxInputTokens(Integer v) { this.maxInputTokens = v; }
        /** Largest completion this deployment can produce (LiteLLM {@code model_info.max_output_tokens}); shown in /models. */
        private Integer maxOutputTokens;
        public Integer getMaxOutputTokens() { return maxOutputTokens; }
        public void setMaxOutputTokens(Integer v) { this.maxOutputTokens = v; }
        public String getModelInfoKey() { return modelInfoKey; }
        public void setModelInfoKey(String v) { this.modelInfoKey = v; }
        /** Per-deployment retry budget (LiteLLM {@code litellm_params.num_retries}); request value wins, else this, else the router policy. */
        private Integer numRetries;
        /** {@code false}: do not send {@code stream_options.include_usage} (providers that reject it); default true. */
        private Boolean streamUsage;
        public Boolean getStreamUsage() { return streamUsage; }
        public void setStreamUsage(Boolean v) { this.streamUsage = v; }
        public Integer getNumRetries() { return numRetries; }
        public void setNumRetries(Integer v) { this.numRetries = v; }
        /** Separate prices per million tokens (LiteLLM {@code input_cost_per_token} x 1e6); win over {@code cost-per-million-tokens} and the catalogue for the response cost. */
        private Double inputCostPerMillion;
        /** Quality tier of this deployment for a quality router (LiteLLM {@code litellm_routing_preferences.quality_tier}); higher = more capable. */
        private Integer qualityTier;
        /** Keywords that, found in the user message, send the request to this deployment's group (LiteLLM {@code litellm_routing_preferences.keywords}). */
        private java.util.List<String> routingKeywords = new java.util.ArrayList<>();
        /**
         * Request types this model is good at, for an adaptive router's cold-start prior (LiteLLM
         * {@code adaptive_router_preferences.strengths}): {@code code-generation}, {@code code-understanding},
         * {@code technical-design}, {@code analytical-reasoning}, {@code writing}, {@code factual-lookup}, {@code general}.
         * {@code quality-tier} (1-3) is the other half of that preference.
         */
        private java.util.List<String> adaptiveStrengths = new java.util.ArrayList<>();
        public java.util.List<String> getAdaptiveStrengths() { return adaptiveStrengths; }
        public void setAdaptiveStrengths(java.util.List<String> v) { this.adaptiveStrengths = v == null ? new java.util.ArrayList<>() : v; }
        /** Tie-break between models of one quality tier, lower wins (LiteLLM {@code litellm_routing_preferences.order}). */
        private Integer routingOrder;
        public Integer getQualityTier() { return qualityTier; }
        public void setQualityTier(Integer v) { this.qualityTier = v; }
        public java.util.List<String> getRoutingKeywords() { return routingKeywords; }
        public void setRoutingKeywords(java.util.List<String> v) { this.routingKeywords = v == null ? new java.util.ArrayList<>() : v; }
        public Integer getRoutingOrder() { return routingOrder; }
        public void setRoutingOrder(Integer v) { this.routingOrder = v; }
        /** Price per million cached prompt tokens read / written (LiteLLM {@code cache_read_input_token_cost} x 1e6); absent: billed at the input price. */
        private Double cacheReadCostPerMillion;
        private Double cacheWriteCostPerMillion;
        public Double getCacheReadCostPerMillion() { return cacheReadCostPerMillion; }
        public void setCacheReadCostPerMillion(Double v) { this.cacheReadCostPerMillion = v; }
        public Double getCacheWriteCostPerMillion() { return cacheWriteCostPerMillion; }
        public void setCacheWriteCostPerMillion(Double v) { this.cacheWriteCostPerMillion = v; }
        private Double outputCostPerMillion;
        public Double getInputCostPerMillion() { return inputCostPerMillion; }
        public void setInputCostPerMillion(Double v) { this.inputCostPerMillion = v; }
        public Double getOutputCostPerMillion() { return outputCostPerMillion; }
        public void setOutputCostPerMillion(Double v) { this.outputCostPerMillion = v; }
        public int getMaxParallelRequests() { return maxParallelRequests; }
        public void setMaxParallelRequests(int v) { this.maxParallelRequests = v; }
    }

    public ProvidersConfig getProviders() {
        return providers;
    }

    public CacheConfig getCache() {
        return cache;
    }

    public McpConfig getMcp() {
        return mcp;
    }

    /** MCP servers the gateway can run tools of, for {@code mcp} tools of {@code /v1/responses} ({@code llmate.mcp.*}). LiteLLM: {@code mcp_servers}. */
    public static class McpConfig {
        /** Servers by name; an {@code mcp} tool selects them with {@code server_url: "llmate_mcp[/name]"}. */
        private java.util.List<McpServer> servers = new java.util.ArrayList<>();
        /** Cap on model/tool rounds of one request (LiteLLM runs one follow-up; default 5). */
        private int maxRounds = 5;
        /** Timeout of each call to a server, in seconds. */
        private int timeoutSeconds = 30;
        public java.util.List<McpServer> getServers() { return servers; }
        public void setServers(java.util.List<McpServer> v) { this.servers = v; }
        public int getMaxRounds() { return maxRounds; }
        public void setMaxRounds(int v) { this.maxRounds = v; }
        public int getTimeoutSeconds() { return timeoutSeconds; }
        public void setTimeoutSeconds(int v) { this.timeoutSeconds = v; }
    }

    /** One MCP server (streamable HTTP transport). */
    public static class McpServer {
        /** Name used in {@code llmate_mcp/<name>} and as the tool-name prefix. */
        private String name;
        /** Endpoint of the server (streamable HTTP, JSON-RPC by POST). */
        private String url;
        /** Extra HTTP headers (e.g. {@code Authorization}). */
        private java.util.Map<String, String> headers = new java.util.LinkedHashMap<>();
        public String getName() { return name; }
        public void setName(String v) { this.name = v; }
        public String getUrl() { return url; }
        public void setUrl(String v) { this.url = v; }
        public java.util.Map<String, String> getHeaders() { return headers; }
        public void setHeaders(java.util.Map<String, String> v) { this.headers = v; }
    }

    public OpenAiPassthroughConfig getOpenaiPassthrough() {
        return openaiPassthrough;
    }

    /** Catch-all {@code /v1/**} forwarding to {@code openai-passthrough} deployments ({@code llmate.openai-passthrough.*}). */
    public static class OpenAiPassthroughConfig {
        /** Model group used by endpoints without a {@code model} (files, batches, vector stores) when the caller sends no {@code x-llmate-model}. LiteLLM: files / batches {@code custom_llm_provider} default. */
        private String defaultModel;
        public String getDefaultModel() { return defaultModel; }
        public void setDefaultModel(String v) { this.defaultModel = v; }
    }

    public StoreConfig getStore() {
        return store;
    }

    /**
     * Store shared by several instances ({@code llmate.store.*}); {@code memory} (default) keeps everything in the process.
     * {@code redis} needs the optional Jedis jar; {@code custom} means an application-provided {@code SharedStore} bean.
     */
    public static class JdbcStoreConfig {
        /** JDBC URL for {@code type=jdbc}; empty = use the application's own {@code DataSource} bean (spring.datasource.*). */
        private String url;
        private String user;
        private String password;
        public String getUrl() { return url; }
        public void setUrl(String v) { this.url = v; }
        public String getUser() { return user; }
        public void setUser(String v) { this.user = v; }
        public String getPassword() { return password; }
        public void setPassword(String v) { this.password = v; }
    }

    public static class RedisStoreConfig {
        /** {@code redis://[:password@]host:port[/db]} or {@code rediss://} for TLS. */
        private String url = "redis://localhost:6379";
        /** {@code host:port} list: when set, a Redis Cluster client is used instead of {@code url}. */
        private java.util.List<String> clusterNodes = new java.util.ArrayList<>();

        public String getUrl() { return url; }
        public void setUrl(String v) { this.url = v; }
        public java.util.List<String> getClusterNodes() { return clusterNodes; }
        public void setClusterNodes(java.util.List<String> v) { this.clusterNodes = v; }
    }

    public static class StoreConfig {
        private String type = "memory";
        private String namespace = "llmate";
        private java.time.Duration timeout = java.time.Duration.ofSeconds(1);
        private int breakerFailureThreshold = 5;
        private java.time.Duration breakerRecoveryTimeout = java.time.Duration.ofSeconds(60);
        private final RedisStoreConfig redis = new RedisStoreConfig();
        /** Interval at which hot counters (per-minute usage) are pushed to the store. */
        private java.time.Duration syncInterval = java.time.Duration.ofSeconds(1);
        /** A key that missed is not asked from the store again within this time. */
        private java.time.Duration readThrottle = java.time.Duration.ofSeconds(1);
        /** Per-family switches, effective only when {@code type} is not {@code memory}. */
        private boolean useCooldowns = true;
        private boolean useUsage = true;
        private boolean usePins = true;
        /** Share the admission queue's priority order across instances (needs a store with SCAN). */
        private boolean useQueue = true;
        public boolean isUseQueue() { return useQueue; }
        public void setUseQueue(boolean v) { this.useQueue = v; }
        private boolean useHealth = true;
        private boolean useSpend = true;
        public boolean isUseSpend() { return useSpend; }
        public void setUseSpend(boolean v) { this.useSpend = v; }
        public boolean isUseHealth() { return useHealth; }
        public void setUseHealth(boolean v) { this.useHealth = v; }
        public boolean isUsePins() { return usePins; }
        public void setUsePins(boolean v) { this.usePins = v; }

        public java.time.Duration getSyncInterval() { return syncInterval; }
        public void setSyncInterval(java.time.Duration v) { this.syncInterval = v; }
        public java.time.Duration getReadThrottle() { return readThrottle; }
        public void setReadThrottle(java.time.Duration v) { this.readThrottle = v; }
        public boolean isUseCooldowns() { return useCooldowns; }
        public void setUseCooldowns(boolean v) { this.useCooldowns = v; }
        public boolean isUseUsage() { return useUsage; }
        public void setUseUsage(boolean v) { this.useUsage = v; }

        public RedisStoreConfig getRedis() { return redis; }
        private final JdbcStoreConfig jdbc = new JdbcStoreConfig();
        public JdbcStoreConfig getJdbc() { return jdbc; }

        public String getType() { return type; }
        public void setType(String v) { this.type = v; }
        public String getNamespace() { return namespace; }
        public void setNamespace(String v) { this.namespace = v; }
        public java.time.Duration getTimeout() { return timeout; }
        public void setTimeout(java.time.Duration v) { this.timeout = v; }
        public int getBreakerFailureThreshold() { return breakerFailureThreshold; }
        public void setBreakerFailureThreshold(int v) { this.breakerFailureThreshold = v; }
        public java.time.Duration getBreakerRecoveryTimeout() { return breakerRecoveryTimeout; }
        public void setBreakerRecoveryTimeout(java.time.Duration v) { this.breakerRecoveryTimeout = v; }
    }

    /**
     * Semantic cache (LiteLLM {@code redis-semantic} / {@code qdrant-semantic} cache params): after an exact-match miss the prompt is
     * embedded and a cached answer to a similar prompt (same model, parameters and tools) is served. Blocking chat only.
     */
    public static class SemanticCacheConfig {
        private boolean enabled;
        /** Model (group or provider/model) that embeds the prompts, called through the router (LiteLLM {@code embedding_model}). */
        private String embeddingModel;
        /** Minimum cosine similarity for a hit, 0..1 (LiteLLM {@code similarity_threshold}, required there). */
        private double threshold = 0.9;
        /** Time to live of an entry; null = the response cache's {@code ttl}. */
        private java.time.Duration ttl;
        /** Entries kept per scope (oldest evicted first). */
        private int maxEntries = 1000;
        /** {@code memory} (default, brute force in the process) or {@code pgvector} (PostgreSQL with the pgvector extension). */
        private String type = "memory";
        /** JDBC URL, user and password of the {@code pgvector} backend; the extension must exist ({@code CREATE EXTENSION vector}). */
        private String url;
        private String user;
        private String password;
        /** Table of the {@code pgvector} backend, created on the first store with the dimension of the first embedding. */
        private String table = "llmate_semantic_cache";

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { this.enabled = v; }
        public String getEmbeddingModel() { return embeddingModel; }
        public void setEmbeddingModel(String v) { this.embeddingModel = v; }
        public double getThreshold() { return threshold; }
        public void setThreshold(double v) { this.threshold = v; }
        public java.time.Duration getTtl() { return ttl; }
        public void setTtl(java.time.Duration v) { this.ttl = v; }
        public int getMaxEntries() { return maxEntries; }
        public void setMaxEntries(int v) { this.maxEntries = v; }
        public String getType() { return type; }
        public void setType(String v) { this.type = v; }
        public String getUrl() { return url; }
        public void setUrl(String v) { this.url = v; }
        public String getUser() { return user; }
        public void setUser(String v) { this.user = v; }
        public String getPassword() { return password; }
        public void setPassword(String v) { this.password = v; }
        public String getTable() { return table; }
        public void setTable(String v) { this.table = v; }
    }

    /** S3-compatible bucket of the {@code s3} cache type (AWS S3, MinIO). */
    public static class S3Config {
        /** Bucket name (LiteLLM {@code s3_bucket_name}). */
        private String bucket;
        /** Key prefix (LiteLLM {@code s3_path}); include a trailing slash. */
        private String prefix = "";
        private String region = "us-east-1";
        /** Endpoint URL (LiteLLM {@code s3_endpoint_url}); blank = AWS. Path-style addressing is used. */
        private String endpoint;
        private String accessKey;
        private String secretKey;

        public String getBucket() { return bucket; }
        public void setBucket(String v) { this.bucket = v; }
        public String getPrefix() { return prefix; }
        public void setPrefix(String v) { this.prefix = v; }
        public String getRegion() { return region; }
        public void setRegion(String v) { this.region = v; }
        public String getEndpoint() { return endpoint; }
        public void setEndpoint(String v) { this.endpoint = v; }
        public String getAccessKey() { return accessKey; }
        public void setAccessKey(String v) { this.accessKey = v; }
        public String getSecretKey() { return secretKey; }
        public void setSecretKey(String v) { this.secretKey = v; }
    }

    /** Response cache (LiteLLM {@code cache_params}); off by default. */
    public static class CacheConfig {
        /** Semantic cache on top of the exact-match cache; see {@link SemanticCacheConfig}. */
        private SemanticCacheConfig semantic = new SemanticCacheConfig();

        public SemanticCacheConfig getSemantic() { return semantic; }
        public void setSemantic(SemanticCacheConfig v) { this.semantic = v; }
        private boolean enabled;
        /**
         * {@code memory} (default, per instance), {@code store}: the shared store of {@code llmate.store.*}, common to all
         * instances, {@code s3}: an S3-compatible bucket ({@link #s3}), or {@code disk}: one file per entry under {@link #diskDirectory} (LiteLLM {@code cache-disk}; local use).
         */
        private String type = "memory";
        /** Directory of the {@code disk} cache; {@code max-entries} caps the files per call type. */
        private String diskDirectory = "llmate-cache";

        /** Settings of the {@code s3} cache type (LiteLLM {@code s3_cache.py}: {@code s3_bucket_name}, {@code s3_path}, {@code s3_endpoint_url}). */
        private S3Config s3 = new S3Config();

        public S3Config getS3() { return s3; }
        public void setS3(S3Config v) { this.s3 = v; }

        public String getDiskDirectory() { return diskDirectory; }
        public void setDiskDirectory(String v) { this.diskDirectory = v; }
        /** Entries whose JSON is longer than this are not written to the shared store. */
        private int maxEntryChars = 4_000_000;

        public String getType() { return type; }
        public void setType(String v) { this.type = v; }
        public int getMaxEntryChars() { return maxEntryChars; }
        public void setMaxEntryChars(int v) { this.maxEntryChars = v; }
        /** {@code default-on}: cache every chat call unless {@code cache.no-cache}; {@code default-off}: only with {@code cache.use=true}. */
        private String mode = "default-on";
        private java.time.Duration ttl = java.time.Duration.ofMinutes(10);
        private String namespace;
        private int maxEntries = 1000;
        /** Call types that are cached (LiteLLM {@code supported_call_types}): chat, embeddings, moderation, images, speech. */
        private java.util.Set<String> supportedCallTypes = new java.util.LinkedHashSet<>(java.util.List.of("chat", "embeddings"));

        public java.util.Set<String> getSupportedCallTypes() { return supportedCallTypes; }
        public void setSupportedCallTypes(java.util.Set<String> v) { this.supportedCallTypes = v; }
        public boolean supports(String callType) {
            return supportedCallTypes != null && supportedCallTypes.stream().anyMatch(t -> t.equalsIgnoreCase(callType));
        }
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { this.enabled = v; }
        public String getMode() { return mode; }
        public void setMode(String v) { this.mode = v; }
        public java.time.Duration getTtl() { return ttl; }
        public void setTtl(java.time.Duration v) { this.ttl = v; }
        public String getNamespace() { return namespace; }
        public void setNamespace(String v) { this.namespace = v; }
        public int getMaxEntries() { return maxEntries; }
        public void setMaxEntries(int v) { this.maxEntries = v; }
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

    public static class FallbackOverride {
        private Double temperature;
        private Integer maxTokens;
        public Double getTemperature() { return temperature; }
        public void setTemperature(Double v) { this.temperature = v; }
        public Integer getMaxTokens() { return maxTokens; }
        public void setMaxTokens(Integer v) { this.maxTokens = v; }
    }

    public static class Budget {
        private double limit;
        private java.time.Duration period = java.time.Duration.ofDays(1);
        public double getLimit() { return limit; }
        public void setLimit(double v) { this.limit = v; }
        public java.time.Duration getPeriod() { return period; }
        public void setPeriod(java.time.Duration v) { this.period = v; }
    }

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

        /** Spend caps per provider id ({@code budgets.openai.limit=100}, {@code budgets.openai.period=7d}); LiteLLM {@code provider_budget_config}. */
        private Map<String, Budget> budgets = new HashMap<>();
        /** UTC time of day ({@code HH:mm}) the daily rpd / tpd windows reset (LiteLLM {@code daily_reset_time}); default 00:00. */
        private String dailyResetTime = "00:00";
        public String getDailyResetTime() { return dailyResetTime; }
        public void setDailyResetTime(String v) { this.dailyResetTime = v; }
        /** Spend caps per request tag ({@code tag-budgets.team-a.limit}) and per {@code tenantId} ({@code tenant-budgets.acme.limit}); a request over its cap gets a 429. */
        private Map<String, Budget> tagBudgets = new HashMap<>();
        private Map<String, Budget> tenantBudgets = new HashMap<>();
        public Map<String, Budget> getTagBudgets() { return tagBudgets; }
        public void setTagBudgets(Map<String, Budget> v) { this.tagBudgets = v == null ? new HashMap<>() : v; }
        public Map<String, Budget> getTenantBudgets() { return tenantBudgets; }
        public void setTenantBudgets(Map<String, Budget> v) { this.tenantBudgets = v == null ? new HashMap<>() : v; }
        /**
         * Cost adjustments per provider id or {@code global} (LiteLLM {@code cost_discount_config} / {@code cost_margin_config}):
         * {@code cost-adjustments.openai.discount=0.05} (5 % off), {@code cost-adjustments.global.margin=0.10} (10 % on top).
         * Discount applies first, then the margin. Provider entry wins over {@code global}.
         */
        private Map<String, CostAdjustment> costAdjustments = new HashMap<>();
        public Map<String, CostAdjustment> getCostAdjustments() { return costAdjustments; }
        public void setCostAdjustments(Map<String, CostAdjustment> v) { this.costAdjustments = v == null ? new HashMap<>() : v; }
        public static class CostAdjustment {
            private double discount;
            private double margin;
            /** Added to every priced call, after discount and margin (LiteLLM {@code cost_margin_config.fixed_amount}). */
            private double fixedAmount;
            public double getDiscount() { return discount; }
            public void setDiscount(double v) { this.discount = v; }
            public double getMargin() { return margin; }
            public void setMargin(double v) { this.margin = v; }
            public double getFixedAmount() { return fixedAmount; }
            public void setFixedAmount(double v) { this.fixedAmount = v; }
        }
        public Map<String, Budget> getBudgets() { return budgets; }
        public void setBudgets(Map<String, Budget> v) { this.budgets = v == null ? new HashMap<>() : v; }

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
        /** Whether a target that cannot serve a request parameter (capability check) falls back to the next target; independent of {@code fallback-on-bad-request} (LiteLLM {@code fallback_on_unsupported_params}). */
        private boolean fallbackOnUnsupportedParams = true;
        public boolean isFallbackOnUnsupportedParams() { return fallbackOnUnsupportedParams; }
        public void setFallbackOnUnsupportedParams(boolean v) { this.fallbackOnUnsupportedParams = v; }
        /**
         * Streams: continue on the next target even after text was already sent to the client
         * (the partial text is passed to the next target as an assistant prefix).
         */
        private boolean midStreamFallback = false;
        /** Add the {@code routing} object (served-by, attempts, retries, depth, duration, cost) to every {@code /chat} response, not only when {@code providerOptions.include_routing=true}. */
        private boolean exposeDecision = false;
        /** Split an embedding batch larger than every deployment's {@code max-batch-size} of the group into chunks, merged in order (LiteLLM batch splitting). Off = refuse. */
        private boolean splitOversizedBatches = false;
        public boolean isSplitOversizedBatches() { return splitOversizedBatches; }
        public void setSplitOversizedBatches(boolean v) { this.splitOversizedBatches = v; }
        public boolean isExposeDecision() { return exposeDecision; }
        public void setExposeDecision(boolean v) { this.exposeDecision = v; }
        /**
         * Context window (max input tokens) per model, keyed by bare model name or {@code provider/model}.
         * A request whose estimated prompt size is far above the window is not sent (pre-call check).
         */
        private Map<String, Integer> maxInputTokens = new HashMap<>();
        /** The estimate is chars/4, so only a prompt above window x tolerance is rejected. 0 disables the check. */
        private double contextWindowTolerance = 2.0;
        /** Refuse a target whose catalogue entry lacks a capability the request needs (vision, tools, response schema). Off by default, like LiteLLM's pre-call checks. */
        private boolean capabilityCheck = false;
        /** With {@code capability-check}: drop what a target cannot do (images, tools, response format, reasoning effort) instead of refusing (LiteLLM {@code drop_params}). */
        private boolean dropParams = false;
        public boolean isDropParams() { return dropParams; }
        public void setDropParams(boolean v) { this.dropParams = v; }
        /**
         * Model catalog (context windows, prices, capabilities). On by default with the bundled catalog;
         * {@code model-catalog-file} overlays a file in the compact form or LiteLLM's
         * {@code model_prices_and_context_window.json}. Explicit {@code max-input-tokens} entries still win.
         */
        private boolean modelCatalogEnabled = true;
        /**
         * Exact token counts for models without a built-in tokenizer: model family prefix (e.g. {@code llama-3},
         * {@code mistral}) to a Hugging Face {@code tokenizer.json} (a path or an http(s) URL). The longest prefix that
         * matches the model name wins. Empty by default: nothing is loaded and the estimate is used. LiteLLM counts
         * with the same Hugging Face tokenizers ({@code token-counter-*} crates).
         */
        private Map<String, String> tokenizers = new HashMap<>();
        /**
         * Class name of the {@code com.llmate.routing.tokenizer.TokenizerProvider} to use instead of the default one
         * (found with {@link java.util.ServiceLoader}; Hugging Face through DJL). Needs a public no-argument constructor.
         */
        private String tokenizerProvider;
        public Map<String, String> getTokenizers() { return tokenizers; }
        public void setTokenizers(Map<String, String> v) { this.tokenizers = v; }
        public String getTokenizerProvider() { return tokenizerProvider; }
        public void setTokenizerProvider(String v) { this.tokenizerProvider = v; }
        private String modelCatalogFile;
        public boolean isModelCatalogEnabled() { return modelCatalogEnabled; }
        public void setModelCatalogEnabled(boolean v) { this.modelCatalogEnabled = v; }
        /** URL of a LiteLLM-format price file pulled at start and every {@code model-catalog-refresh-interval}; its entries overlay the catalogue. Off when unset. */
        private String modelCatalogUrl;
        private java.time.Duration modelCatalogRefreshInterval = java.time.Duration.ofHours(24);
        public String getModelCatalogUrl() { return modelCatalogUrl; }
        public void setModelCatalogUrl(String v) { this.modelCatalogUrl = v; }
        public java.time.Duration getModelCatalogRefreshInterval() { return modelCatalogRefreshInterval; }
        public void setModelCatalogRefreshInterval(java.time.Duration v) { this.modelCatalogRefreshInterval = v; }
        public String getModelCatalogFile() { return modelCatalogFile; }
        public void setModelCatalogFile(String v) { this.modelCatalogFile = v; }
        /** Router-wide default timeout of one call (LiteLLM {@code router_settings.timeout}); null = adapter's own. Request and deployment values win. */
        private java.time.Duration timeout;
        /** Router-wide default wait for the first chunk of a stream (LiteLLM {@code stream_timeout}); null = none. */
        private java.time.Duration streamTimeout;
        /** Router-wide default maximum gap between two stream chunks; null = none. */
        private java.time.Duration streamIdleTimeout;
        public java.time.Duration getStreamIdleTimeout() { return streamIdleTimeout; }
        public void setStreamIdleTimeout(java.time.Duration v) { this.streamIdleTimeout = v; }
        public java.time.Duration getTimeout() { return timeout; }
        public void setTimeout(java.time.Duration v) { this.timeout = v; }
        public java.time.Duration getStreamTimeout() { return streamTimeout; }
        public void setStreamTimeout(java.time.Duration v) { this.streamTimeout = v; }
        /** Retry policy (see {@link RetryConfig}). */
        private RetryConfig retry = new RetryConfig();
        /** Cooldown of failing fallback targets (see {@link CooldownConfig}). */
        private CooldownConfig cooldown = new CooldownConfig();
        private final AlertingConfig alerting = new AlertingConfig();
        public AlertingConfig getAlerting() { return alerting; }
        private final QueueConfig queue = new QueueConfig();
        public QueueConfig getQueue() { return queue; }
        private DynamicQueueConfig dynamicQueue = new DynamicQueueConfig();
        public DynamicQueueConfig getDynamicQueue() { return dynamicQueue; }
        public void setDynamicQueue(DynamicQueueConfig v) { this.dynamicQueue = v == null ? new DynamicQueueConfig() : v; }
        private HealthCheckConfig healthCheck = new HealthCheckConfig();
        public HealthCheckConfig getHealthCheck() { return healthCheck; }
        public void setHealthCheck(HealthCheckConfig v) { this.healthCheck = v == null ? new HealthCheckConfig() : v; }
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
        /** A {@code provider/model} shorthand runs as a one-deployment group (stats, cooldown, queue, group logic). */
        private boolean implicitDeployments = true;

        /**
         * Hard deployment limits: a deployment at its max-parallel-requests / rpm / tpm is refused with a
         * rate-limit error (so the fallback chain can take over) instead of being called when no sibling is free.
         * Blocking chat only. Default off: the limits stay soft.
         */
        private boolean hardLimits = false;
        public boolean isHardLimits() { return hardLimits; }
        public void setHardLimits(boolean v) { this.hardLimits = v; }

        /** Deployment selection inside a model group: simple-shuffle (default), least-busy, latency-based-routing. */
        private String strategy = "simple-shuffle";

        /**
         * Strategy arguments (LiteLLM {@code routing_strategy_args}); supported: {@code latency-buffer} (e.g. 0.1),
         * {@code ttl} (seconds), {@code max-samples} (whole number: average of the last N latencies instead of the
         * moving average).
         */
        private Map<String, Double> strategyArgs = new java.util.LinkedHashMap<>();
        public Map<String, Double> getStrategyArgs() { return strategyArgs; }
        public void setStrategyArgs(Map<String, Double> v) { this.strategyArgs = v; }

        /**
         * When true, an invalid {@code llmate.model-list} entry is skipped with a WARN instead of stopping startup
         * (LiteLLM {@code ignore_invalid_deployments}). Default ids count only the entries that got that far.
         */
        private boolean ignoreInvalidDeployments = false;

        /**
         * When true, a deployment without {@code supported-endpoints} serves only what the catalogue {@code mode} of its model says
         * (chat, or embeddings), like LiteLLM's {@code enforce_supported_endpoints}. Off by default: a model missing from the
         * catalogue, or mislabelled in it, keeps serving everything.
         */
        private boolean endpointsFromCatalog = false;
        public boolean isEndpointsFromCatalog() { return endpointsFromCatalog; }
        public void setEndpointsFromCatalog(boolean v) { this.endpointsFromCatalog = v; }

        /**
         * When true, startup fails if one upstream (provider type, base URL, model, key) is declared in two model groups with
         * different rpm / tpm / max-parallel-requests, since each group would count its own usage (LiteLLM
         * {@code enable_cross_model_group_collision_check}). Default false: a WARN.
         */
        private boolean crossGroupCollisionCheck = false;

        /** Sibling failover inside one order tier picks the next deployment by weight instead of list order (LiteLLM {@code enable_weighted_failover}). */
        private boolean weightedFailover = false;
        public boolean isWeightedFailover() { return weightedFailover; }
        public void setWeightedFailover(boolean v) { this.weightedFailover = v; }
        public boolean isCrossGroupCollisionCheck() { return crossGroupCollisionCheck; }
        public void setCrossGroupCollisionCheck(boolean v) { this.crossGroupCollisionCheck = v; }

        /**
         * Per-target request overrides for fallback hops (LiteLLM dict fallback targets such as
         * {@code {"model": "x", "temperature": 0}}). Key = {@code provider/model} or deployment {@code id/model} of
         * the target as shown in {@code x-llmate-attempted}; used only when that target is reached as a fallback.
         */
        private Map<String, FallbackOverride> fallbackOverrides = new HashMap<>();
        public Map<String, FallbackOverride> getFallbackOverrides() { return fallbackOverrides; }
        public void setFallbackOverrides(Map<String, FallbackOverride> v) { this.fallbackOverrides = v == null ? new HashMap<>() : v; }

        /**
         * Session affinity (LiteLLM session pin): a chat request with {@code providerOptions.session_id} keeps
         * going to the deployment of its model group that served the previous request, for {@code affinity-ttl},
         * unless that deployment is cooling down or no longer matches the tags; after a failover the session is
         * re-pinned on the deployment that served.
         */
        private boolean affinityEnabled = false;
        /**
         * Prompt-caching-aware routing (LiteLLM prompt_caching_deployment_check): a chat request without
         * {@code session_id} whose messages before the last one total at least {@code prompt-cache-min-chars}
         * characters is pinned, by a hash of that prefix, to the deployment that served it, for {@code prompt-cache-ttl}
         * (5 min is the Anthropic cache life), so the next request with the same prefix hits the provider's prompt cache.
         */
        private boolean promptCacheAffinity = false;
        private int promptCacheMinChars = 4096;
        /**
         * Minimum prefix in tokens (exact count for OpenAI-family models, estimate otherwise). Unset: the character minimum
         * above applies. {@code 0}: the provider's own minimum by model family (Anthropic 1 024, Claude Haiku 2 048, OpenAI 1 024).
         */
        private Integer promptCacheMinTokens;
        public Integer getPromptCacheMinTokens() { return promptCacheMinTokens; }
        public void setPromptCacheMinTokens(Integer v) { this.promptCacheMinTokens = v; }
        private java.time.Duration promptCacheTtl = java.time.Duration.ofMinutes(5);
        public boolean isPromptCacheAffinity() { return promptCacheAffinity; }
        public void setPromptCacheAffinity(boolean v) { this.promptCacheAffinity = v; }
        public int getPromptCacheMinChars() { return promptCacheMinChars; }
        public void setPromptCacheMinChars(int v) { this.promptCacheMinChars = v; }
        public java.time.Duration getPromptCacheTtl() { return promptCacheTtl; }
        public void setPromptCacheTtl(java.time.Duration v) { this.promptCacheTtl = v; }
        private java.time.Duration affinityTtl = java.time.Duration.ofHours(1);
        /**
         * Tenant affinity (LiteLLM API-key affinity, keyed by the request's {@code tenantId}): a request with no session
         * and no long prompt prefix is pinned to the deployment that served its tenant, for {@code affinity-ttl}. Off by
         * default; a group's {@code affinity-groups} list must name {@code tenant} to use it.
         */
        private boolean tenantAffinity = false;
        public boolean isTenantAffinity() { return tenantAffinity; }
        public void setTenantAffinity(boolean v) { this.tenantAffinity = v; }
        public boolean isAffinityEnabled() { return affinityEnabled; }
        public void setAffinityEnabled(boolean v) { this.affinityEnabled = v; }
        public java.time.Duration getAffinityTtl() { return affinityTtl; }
        public void setAffinityTtl(java.time.Duration v) { this.affinityTtl = v; }
        /**
         * Per model group, the affinity checks it uses: {@code session}, {@code prompt-caching} (LiteLLM
         * {@code model_group_affinity_config}). Still needs the global switch. A group not listed uses both.
         */
        private Map<String, List<String>> affinityGroups = new HashMap<>();
        public Map<String, List<String>> getAffinityGroups() { return affinityGroups; }
        public void setAffinityGroups(Map<String, List<String>> v) { this.affinityGroups = v == null ? new HashMap<>() : v; }

        /**
         * Complexity router (LiteLLM {@code complexity_router}). A chat request whose model equals
         * {@code complexity-model} (default {@code auto}) is classified from its last user message and sent to the
         * model named by {@code complexity-tiers.<simple|medium|complex|reasoning>} (a group, alias or provider/model).
         */
        private boolean complexityEnabled = false;
        private String complexityModel = "auto";
        private Map<String, String> complexityTiers = new HashMap<>();
        public boolean isComplexityEnabled() { return complexityEnabled; }
        public void setComplexityEnabled(boolean v) { this.complexityEnabled = v; }
        public String getComplexityModel() { return complexityModel; }
        public void setComplexityModel(String v) { this.complexityModel = v; }
        /** Score at or below which a prompt is {@code simple-medium} / {@code medium-complex} / {@code complex-reasoning} (defaults 0 / 2 / 4). */
        private Map<String, Integer> complexityBoundaries = new HashMap<>();
        /** Tier name to keywords: a prompt containing one is at least that tier (LiteLLM {@code KeywordTierRule}). */
        private Map<String, java.util.List<String>> complexityKeywordRules = new HashMap<>();
        /**
         * {@code legacy} (default): the integer keyword scorer. {@code weighted}: LiteLLM's {@code classifier_type: heuristic}
         * scorer (seven weighted dimensions, float score, boundaries 0.15 / 0.35 / 0.60), configured by
         * {@code complexity-dimension-weights}, {@code complexity-score-boundaries} and
         * {@code complexity-reasoning-override-min-score}.
         */
        private String complexityScorer = "legacy";
        /** Weighted scorer: weight by LiteLLM dimension name ({@code tokenCount}, {@code codePresence}, ...); missing = LiteLLM default. */
        private Map<String, Double> complexityDimensionWeights = new HashMap<>();
        /** Weighted scorer: {@code simple-medium} / {@code medium-complex} / {@code complex-reasoning} score boundaries (LiteLLM {@code tier_boundaries}). */
        private Map<String, Double> complexityScoreBoundaries = new HashMap<>();
        /** Weighted scorer: score a request needs before two reasoning markers promote it to reasoning (LiteLLM {@code reasoning_override_min_score}); null = the simple-medium boundary. */
        private Double complexityReasoningOverrideMinScore;
        public String getComplexityScorer() { return complexityScorer; }
        public void setComplexityScorer(String v) { this.complexityScorer = v == null ? "legacy" : v; }
        public Map<String, Double> getComplexityDimensionWeights() { return complexityDimensionWeights; }
        public void setComplexityDimensionWeights(Map<String, Double> v) { this.complexityDimensionWeights = v == null ? new HashMap<>() : v; }
        public Map<String, Double> getComplexityScoreBoundaries() { return complexityScoreBoundaries; }
        public void setComplexityScoreBoundaries(Map<String, Double> v) { this.complexityScoreBoundaries = v == null ? new HashMap<>() : v; }
        public Double getComplexityReasoningOverrideMinScore() { return complexityReasoningOverrideMinScore; }
        public void setComplexityReasoningOverrideMinScore(Double v) { this.complexityReasoningOverrideMinScore = v; }
        /**
         * Modality gate (LiteLLM {@code modality_routing}): a request with images or audio whose tier model is declared
         * without that capability (catalogue or deployment override; unmapped models stay routable) goes to the nearest
         * higher tier whose model has it, then {@code complexity-default-model}, else a 400.
         */
        private boolean complexityModalityRouting = false;
        /** Fallback model of the modality gate (LiteLLM {@code default_model}); unset = none. */
        private String complexityDefaultModel;
        public boolean isComplexityModalityRouting() { return complexityModalityRouting; }
        public void setComplexityModalityRouting(boolean v) { this.complexityModalityRouting = v; }
        public String getComplexityDefaultModel() { return complexityDefaultModel; }
        public void setComplexityDefaultModel(String v) { this.complexityDefaultModel = v; }
        /** Stall escalation (LiteLLM {@code stall_escalation_enabled}): a stuck task moves one tier up. Off by default. */
        private boolean complexityStallEscalation = false;
        /** How many of the assistant's latest tool calls the stall detector looks at (LiteLLM {@code stall_escalation_window}, default 6). */
        private int complexityStallWindow = 6;
        /** Repeats of the newest tool call within the window that make a stall (LiteLLM {@code stall_escalation_repeat_threshold}, default 3). */
        private int complexityStallRepeatThreshold = 3;
        /** Pin the tier chosen on a session's first turn ({@code providerOptions.session_id}) for its later turns (LiteLLM {@code session_affinity}). Off by default. */
        private boolean complexitySessionAffinity = false;
        /** Idle TTL of the tier pin, refreshed on use (LiteLLM {@code session_affinity_ttl_seconds}, default 3600 s). */
        private java.time.Duration complexitySessionAffinityTtl = java.time.Duration.ofHours(1);
        /**
         * LAR-1 routing (LiteLLM {@code routing_strategy: lar1}): a chat request is routed by the agent confidence in
         * {@code providerOptions.lar1} ({@code confidence} 0..1, {@code evidence[]}, {@code time}) to the deployments tagged
         * {@code lar1:cloud-smart}, {@code lar1:cloud-fast}, {@code lar1:local} or {@code lar1:deep} (LiteLLM {@code model_info.type}).
         * No deployment of that type: the normal pick (LiteLLM takes the first healthy one). Off by default.
         */
        private boolean lar1 = false;
        /** Confidence below this is {@code cloud-smart} (LiteLLM {@code confidence_threshold_low}, default 0.3). */
        private double lar1ConfidenceThresholdLow = 0.3;
        /** Confidence below this is {@code cloud-fast} (LiteLLM {@code confidence_threshold_medium}, default 0.5). */
        private double lar1ConfidenceThresholdMedium = 0.5;
        /** Confidence below this is {@code local}, from it {@code deep} (LiteLLM {@code confidence_threshold_high}, default 0.7). */
        private double lar1ConfidenceThresholdHigh = 0.7;
        public boolean isLar1() { return lar1; }
        public void setLar1(boolean v) { this.lar1 = v; }
        public double getLar1ConfidenceThresholdLow() { return lar1ConfidenceThresholdLow; }
        public void setLar1ConfidenceThresholdLow(double v) { this.lar1ConfidenceThresholdLow = v; }
        public double getLar1ConfidenceThresholdMedium() { return lar1ConfidenceThresholdMedium; }
        public void setLar1ConfidenceThresholdMedium(double v) { this.lar1ConfidenceThresholdMedium = v; }
        public double getLar1ConfidenceThresholdHigh() { return lar1ConfidenceThresholdHigh; }
        public void setLar1ConfidenceThresholdHigh(double v) { this.lar1ConfidenceThresholdHigh = v; }
        public boolean isComplexityStallEscalation() { return complexityStallEscalation; }
        public void setComplexityStallEscalation(boolean v) { this.complexityStallEscalation = v; }
        public int getComplexityStallWindow() { return complexityStallWindow; }
        public void setComplexityStallWindow(int v) { this.complexityStallWindow = Math.max(1, v); }
        public int getComplexityStallRepeatThreshold() { return complexityStallRepeatThreshold; }
        public void setComplexityStallRepeatThreshold(int v) { this.complexityStallRepeatThreshold = Math.max(2, v); }
        public boolean isComplexitySessionAffinity() { return complexitySessionAffinity; }
        public void setComplexitySessionAffinity(boolean v) { this.complexitySessionAffinity = v; }
        public java.time.Duration getComplexitySessionAffinityTtl() { return complexitySessionAffinityTtl; }
        public void setComplexitySessionAffinityTtl(java.time.Duration v) { this.complexitySessionAffinityTtl = v == null || v.isZero() || v.isNegative() ? java.time.Duration.ofHours(1) : v; }
        /**
         * Auto (semantic) routers (LiteLLM {@code auto_router}), by name: a chat request whose model equals the name is
         * embedded and sent to the model of its best matching route, else to the default model.
         */
        private Map<String, AutoRouterConfig> autoRouters = new HashMap<>();
        /**
         * Quality routers by name (LiteLLM {@code quality_router}): a chat request whose model is the router's name goes to a model
         * group of {@code available-models} by keyword, else by the quality tier its complexity maps to.
         */
        private Map<String, QualityRouterConfig> qualityRouters = new HashMap<>();
        public Map<String, QualityRouterConfig> getQualityRouters() { return qualityRouters; }
        public void setQualityRouters(Map<String, QualityRouterConfig> v) { this.qualityRouters = v == null ? new HashMap<>() : v; }

        /** One quality router: LiteLLM {@code available_models}, {@code default_model}, {@code complexity_to_quality}. */
        public static class QualityRouterConfig {
            private java.util.List<String> availableModels = new java.util.ArrayList<>();
            private String defaultModel;
            private Map<String, Integer> complexityToQuality = new HashMap<>(Map.of("simple", 1, "medium", 2, "complex", 3, "reasoning", 4));
            public java.util.List<String> getAvailableModels() { return availableModels; }
            public void setAvailableModels(java.util.List<String> v) { this.availableModels = v == null ? new java.util.ArrayList<>() : v; }
            public String getDefaultModel() { return defaultModel; }
            public void setDefaultModel(String v) { this.defaultModel = v; }
            public Map<String, Integer> getComplexityToQuality() { return complexityToQuality; }
            public void setComplexityToQuality(Map<String, Integer> v) { this.complexityToQuality = v == null ? new HashMap<>() : v; }
        }

        private Map<String, AdaptiveRouterConfig> adaptiveRouters = new HashMap<>();
        public Map<String, AdaptiveRouterConfig> getAdaptiveRouters() { return adaptiveRouters; }
        public void setAdaptiveRouters(Map<String, AdaptiveRouterConfig> v) { this.adaptiveRouters = v == null ? new HashMap<>() : v; }

        /**
         * One adaptive (bandit) router, picked by the request's model name (LiteLLM {@code adaptive_routers}):
         * {@code available-models} must each have a model-list entry with {@code quality-tier} (1-3). Each request
         * Thompson-samples every eligible model; the signals of the conversation so far train the model that served the
         * previous turn. The request field {@code min_quality_tier} (provider option) excludes lower tiers (LiteLLM header
         * {@code x-litellm-min-quality-tier}).
         */
        public static class AdaptiveRouterConfig {
            private java.util.List<String> availableModels = new java.util.ArrayList<>();
            /** Used when no available model reaches the request's {@code min_quality_tier}. */
            private String defaultModel;
            /** Score weights of the sampled quality and of the normalized cost (LiteLLM {@code weights}). */
            private double qualityWeight = 0.7;
            private double costWeight = 0.3;
            public java.util.List<String> getAvailableModels() { return availableModels; }
            public void setAvailableModels(java.util.List<String> v) { this.availableModels = v == null ? new java.util.ArrayList<>() : v; }
            public String getDefaultModel() { return defaultModel; }
            public void setDefaultModel(String v) { this.defaultModel = v; }
            public double getQualityWeight() { return qualityWeight; }
            public void setQualityWeight(double v) { this.qualityWeight = v; }
            public double getCostWeight() { return costWeight; }
            public void setCostWeight(double v) { this.costWeight = v; }
        }

        public Map<String, AutoRouterConfig> getAutoRouters() { return autoRouters; }
        public void setAutoRouters(Map<String, AutoRouterConfig> v) { this.autoRouters = v == null ? new HashMap<>() : v; }

        /** One auto router: LiteLLM {@code auto_router_embedding_model}, {@code auto_router_default_model}, {@code max_input_chars}, {@code routes}. */
        public static class AutoRouterConfig {
            private String embeddingModel;
            private String defaultModel;
            private int maxInputChars = 2000;
            private java.util.List<AutoRoute> routes = new java.util.ArrayList<>();
            public String getEmbeddingModel() { return embeddingModel; }
            public void setEmbeddingModel(String v) { this.embeddingModel = v; }
            public String getDefaultModel() { return defaultModel; }
            public void setDefaultModel(String v) { this.defaultModel = v; }
            public int getMaxInputChars() { return maxInputChars; }
            public void setMaxInputChars(int v) { this.maxInputChars = v; }
            public java.util.List<AutoRoute> getRoutes() { return routes; }
            public void setRoutes(java.util.List<AutoRoute> v) { this.routes = v == null ? new java.util.ArrayList<>() : v; }
        }

        /** A route of an auto router: {@code target} is the model (group, alias or provider/model) it sends to (LiteLLM route {@code name}). */
        public static class AutoRoute {
            private String target;
            private java.util.List<String> utterances = new java.util.ArrayList<>();
            private Double threshold;
            public String getTarget() { return target; }
            public void setTarget(String v) { this.target = v; }
            public java.util.List<String> getUtterances() { return utterances; }
            public void setUtterances(java.util.List<String> v) { this.utterances = v == null ? new java.util.ArrayList<>() : v; }
            public Double getThreshold() { return threshold; }
            public void setThreshold(Double v) { this.threshold = v; }
        }
        /** How many of the last user messages are scored together (default 1). */
        private int complexityLastMessages = 1;
        public Map<String, Integer> getComplexityBoundaries() { return complexityBoundaries; }
        public void setComplexityBoundaries(Map<String, Integer> v) { this.complexityBoundaries = v == null ? new HashMap<>() : v; }
        public Map<String, java.util.List<String>> getComplexityKeywordRules() { return complexityKeywordRules; }
        public void setComplexityKeywordRules(Map<String, java.util.List<String>> v) { this.complexityKeywordRules = v == null ? new HashMap<>() : v; }
        /** Scoring keyword lists by dimension ({@code code}, {@code reasoning}, {@code simple}); empty = built-in lists. */
        private Map<String, java.util.List<String>> complexityKeywords = new HashMap<>();
        /** Integer scoring weights by dimension ({@code code}, {@code reasoning}, {@code multistep}, {@code simple}). */
        private Map<String, Integer> complexityWeights = new HashMap<>();
        /**
         * {@code heuristic} (default), {@code llm}, {@code heuristic-first} or {@code hybrid}. {@code llm} asks
         * {@code complexity-classifier-model} for the tier (heuristic on failure). {@code heuristic-first} and {@code hybrid}
         * score locally with the weighted scorer and ask the classifier only when the local verdict is not decided:
         * {@code heuristic-first} when the tier is above {@code complexity-heuristic-first-max-tier}, {@code hybrid} when
         * the score is within {@code complexity-hybrid-boundary-margin} of a boundary; both when no dimension fired or the
         * request has images (LiteLLM {@code classifier_type}).
         */
        private String complexityClassifier = "heuristic";
        private String complexityClassifierModel;
        /** {@code heuristic-first}: the highest tier the local scorer decides alone (LiteLLM {@code heuristic_first_max_tier}); unset = always ask. */
        private String complexityHeuristicFirstMaxTier;
        /** {@code hybrid}: how close to a boundary a score must be to ask the classifier (LiteLLM {@code hybrid_boundary_margin}); unset = always ask. */
        private Double complexityHybridBoundaryMargin;
        public String getComplexityHeuristicFirstMaxTier() { return complexityHeuristicFirstMaxTier; }
        public void setComplexityHeuristicFirstMaxTier(String v) { this.complexityHeuristicFirstMaxTier = v; }
        public Double getComplexityHybridBoundaryMargin() { return complexityHybridBoundaryMargin; }
        public void setComplexityHybridBoundaryMargin(Double v) { this.complexityHybridBoundaryMargin = v; }
        private long complexityClassifierTimeoutMs = 3000;
        public String getComplexityClassifier() { return complexityClassifier; }
        public void setComplexityClassifier(String v) { this.complexityClassifier = v == null ? "heuristic" : v; }
        public String getComplexityClassifierModel() { return complexityClassifierModel; }
        public void setComplexityClassifierModel(String v) { this.complexityClassifierModel = v; }
        public long getComplexityClassifierTimeoutMs() { return complexityClassifierTimeoutMs; }
        public void setComplexityClassifierTimeoutMs(long v) { this.complexityClassifierTimeoutMs = Math.max(1, v); }
        public Map<String, java.util.List<String>> getComplexityKeywords() { return complexityKeywords; }
        public void setComplexityKeywords(Map<String, java.util.List<String>> v) { this.complexityKeywords = v == null ? new HashMap<>() : v; }
        public Map<String, Integer> getComplexityWeights() { return complexityWeights; }
        public void setComplexityWeights(Map<String, Integer> v) { this.complexityWeights = v == null ? new HashMap<>() : v; }
        public int getComplexityLastMessages() { return complexityLastMessages; }
        public void setComplexityLastMessages(int v) { this.complexityLastMessages = Math.max(1, v); }
        public Map<String, String> getComplexityTiers() { return complexityTiers; }
        public void setComplexityTiers(Map<String, String> v) { this.complexityTiers = v == null ? new HashMap<>() : v; }

        /** Tags applied to chat requests that carry no {@code providerOptions.tags} (LiteLLM default tags). */
        private java.util.List<String> defaultTags = new java.util.ArrayList<>();

        /**
         * LiteLLM {@code tag_routing_prefix}: when set, only request tags starting with it route (the prefix is
         * stripped); other tags are ignored by routing. Empty: every request tag routes.
         */
        private String tagRoutingPrefix = "";
        public String getTagRoutingPrefix() { return tagRoutingPrefix; }
        public void setTagRoutingPrefix(String v) { this.tagRoutingPrefix = v == null ? "" : v.trim().toLowerCase(java.util.Locale.ROOT); }
        public java.util.List<String> getDefaultTags() { return defaultTags; }
        public void setDefaultTags(java.util.List<String> v) { this.defaultTags = v == null ? new java.util.ArrayList<>() : v; }

        /**
         * Model groups whose chat calls get the client's {@code x-*} headers (not {@code x-stainless*}, never
         * {@code x-llmate-*} or {@code authorization}) and {@code anthropic-beta} forwarded to the provider
         * (LiteLLM {@code model_group_settings.forward_client_headers_to_llm_api}).
         */
        private java.util.List<String> forwardClientHeaders = new java.util.ArrayList<>();
        public java.util.List<String> getForwardClientHeaders() { return forwardClientHeaders; }
        public void setForwardClientHeaders(java.util.List<String> v) { this.forwardClientHeaders = v == null ? new java.util.ArrayList<>() : v; }
        public boolean isIgnoreInvalidDeployments() { return ignoreInvalidDeployments; }
        public void setIgnoreInvalidDeployments(boolean v) { this.ignoreInvalidDeployments = v; }

        /** Per-group override of {@link #strategy} (LiteLLM routing-group scope), keyed by group name. */
        /** Routing groups (LiteLLM {@code routing_groups}): a callable name over the deployments of several model groups. */
        private java.util.List<RoutingGroup> routingGroups = new java.util.ArrayList<>();
        public java.util.List<RoutingGroup> getRoutingGroups() { return routingGroups; }
        public void setRoutingGroups(java.util.List<RoutingGroup> v) { this.routingGroups = v; }

        public static class RoutingGroup {
            private String name;
            private java.util.List<String> members = new java.util.ArrayList<>();
            /** True: member i (list order) gets {@code order} i+1, so lower members are tried first and fall back to later ones. */
            private boolean priorityMode;
            public String getName() { return name; }
            public void setName(String v) { this.name = v; }
            public java.util.List<String> getMembers() { return members; }
            public void setMembers(java.util.List<String> v) { this.members = v; }
            public boolean isPriorityMode() { return priorityMode; }
            public void setPriorityMode(boolean v) { this.priorityMode = v; }
            /**
             * Explicit priority per member group (member name to {@code order}, 1 = first). A listed member's
             * deployments get that order whatever the list position; the others follow {@code priorityMode}.
             */
            private java.util.Map<String, Integer> memberPriorities = new java.util.LinkedHashMap<>();
            public java.util.Map<String, Integer> getMemberPriorities() { return memberPriorities; }
            public void setMemberPriorities(java.util.Map<String, Integer> v) { this.memberPriorities = v; }
        }

        private Map<String, String> groupStrategy = new java.util.LinkedHashMap<>();
        public Map<String, String> getGroupStrategy() { return groupStrategy; }
        public void setGroupStrategy(Map<String, String> v) { this.groupStrategy = v; }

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
        public boolean isCapabilityCheck() { return capabilityCheck; }
        public void setCapabilityCheck(boolean v) { this.capabilityCheck = v; }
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
        public String getStrategy() { return strategy; }
        public void setStrategy(String v) { this.strategy = v; }
        public boolean isImplicitDeployments() { return implicitDeployments; }
        public void setImplicitDeployments(boolean v) { this.implicitDeployments = v; }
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

        /** Alias objects (LiteLLM {@code model_group_alias} with {@code hidden}); an entry here wins over {@link #aliases}. */
        private Map<String, AliasEntry> aliasConfig = new HashMap<>();

        public Map<String, AliasEntry> getAliasConfig() {
            return aliasConfig;
        }

        public void setAliasConfig(Map<String, AliasEntry> v) {
            this.aliasConfig = v;
        }

        /** All aliases: plain map plus alias-config targets. */
        public Map<String, String> effectiveAliases() {
            Map<String, String> m = new HashMap<>(aliases);
            aliasConfig.forEach((k, v) -> {
                if (v.getTarget() != null && !v.getTarget().isBlank()) {
                    m.put(k, v.getTarget());
                }
            });
            return m;
        }

        /** Aliases to list in /models: effective ones without the hidden ones. */
        public Map<String, String> visibleAliases() {
            Map<String, String> m = new java.util.TreeMap<>(effectiveAliases());
            aliasConfig.forEach((k, v) -> {
                if (v.isHidden()) {
                    m.remove(k);
                }
            });
            return m;
        }

        public static class AliasEntry {
            private String target;
            private boolean hidden;

            public String getTarget() { return target; }
            public void setTarget(String v) { this.target = v; }
            public boolean isHidden() { return hidden; }
            public void setHidden(boolean v) { this.hidden = v; }
        }

        public List<String> getFallbacks() {
            return fallbacks;
        }

        public void setFallbacks(List<String> v) {
            this.fallbacks = v;
        }
    }

    /** Priority wait line for model groups whose deployments are all at a soft cap (LiteLLM scheduler). Off by default. */
    public static class QueueConfig {
        private boolean enabled = false;
        /** Longest wait of a queued request; the request's own {@code providerOptions.timeout} can shorten it. */
        private java.time.Duration maxWait = java.time.Duration.ofSeconds(30);
        /** Priority of a request that gives none (0 = first, 255 = last). */
        private int defaultPriority = 0;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { this.enabled = v; }
        public java.time.Duration getMaxWait() { return maxWait; }
        public void setMaxWait(java.time.Duration v) { this.maxWait = v; }
        public int getDefaultPriority() { return defaultPriority; }
        public void setDefaultPriority(int v) { this.defaultPriority = v; }
    }

    /** Background health checks (LiteLLM health-check routing). Off by default. */
    /**
     * Dynamic queue on provider overload (LiteLLM {@code router_settings.dynamic_queue}): a deployment that answers 429 / 529
     * is congested; attempts on it wait in priority order and one probe at a time tests it, instead of being retried at once
     * or putting the deployment in cooldown. Applies to blocking chat calls.
     */
    public static class DynamicQueueConfig {
        private boolean enabled = false;
        /** Longest total queue wait of one request across all its attempts (LiteLLM {@code queue_timeout}, 30 s). */
        private java.time.Duration queueTimeout = java.time.Duration.ofSeconds(30);
        /** Waiters one deployment may hold, 1-64 (LiteLLM {@code max_waiting}, required when enabled). */
        private int maxWaiting = 0;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { this.enabled = v; }
        public java.time.Duration getQueueTimeout() { return queueTimeout; }
        public void setQueueTimeout(java.time.Duration v) { this.queueTimeout = v; }
        public int getMaxWaiting() { return maxWaiting; }
        public void setMaxWaiting(int v) { this.maxWaiting = v; }
    }

    public static class HealthCheckConfig {
        private boolean enabled = false;
        private java.time.Duration interval = java.time.Duration.ofSeconds(30);
        /** A provider found unhealthy is skipped as a candidate for {@code interval x staleness-factor}. */
        private int stalenessFactor = 2;
        /** {@code models} (default): the adapter's own availability probe; {@code chat}: a 1-token chat on the deployment's model. */
        private String mode = "models";
        public String getMode() { return mode; }
        public void setMode(String v) {
            String m = v == null ? "models" : v.trim().toLowerCase(java.util.Locale.ROOT);
            if (!m.equals("models") && !m.equals("chat")) {
                throw new IllegalArgumentException("llmate.routing.health-check.mode must be 'models' or 'chat'");
            }
            this.mode = m;
        }
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { this.enabled = v; }
        public java.time.Duration getInterval() { return interval; }
        public void setInterval(java.time.Duration v) { this.interval = v; }
        public int getStalenessFactor() { return stalenessFactor; }
        public void setStalenessFactor(int v) { this.stalenessFactor = Math.max(1, v); }
    }

    /** Alert on a storm of failures, fallbacks or cooldowns (LiteLLM {@code alerting_config}). */
    public static class AlertingConfig {
        /** Events of one kind (failures, fallbacks, cooldowns) per rolling minute that raise an alert; 0 = off. */
        private int thresholdPerMinute = 0;
        /** Optional webhook that receives the alert as a JSON POST ({@code {"text": "..."}}, Slack style); the log always gets it. */
        private String webhookUrl;
        /** Minimum time between two alerts of the same kind. */
        private java.time.Duration minInterval = java.time.Duration.ofMinutes(5);
        public int getThresholdPerMinute() { return thresholdPerMinute; }
        public void setThresholdPerMinute(int v) { this.thresholdPerMinute = v; }
        public String getWebhookUrl() { return webhookUrl; }
        public void setWebhookUrl(String v) { this.webhookUrl = v; }
        public java.time.Duration getMinInterval() { return minInterval; }
        public void setMinInterval(java.time.Duration v) { this.minInterval = v; }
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
        /** A group's only deployment cools down only past this many requests/minute, all failed (LiteLLM 1000). */
        private int soloBusyRequests = 1000;
        public int getSoloBusyRequests() { return soloBusyRequests; }
        public void setSoloBusyRequests(int v) { this.soloBusyRequests = v; }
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
