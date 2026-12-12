package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmChatResponse {
    private String id;
    private String provider;
    private String model;
    private List<LlmChoice> choices;
    private LlmUsage usage;
    private Instant createdAt;

    /** "provider/model" that finally served the request (set by the gateway). */
    private String servedBy;
    /** Number of fallback targets used before success (0 = the primary served it). */
    private int fallbackDepth;
    /** Retries spent on the serving target and on failed targets before it. */
    private int retries;
    /** Every "provider/model" target tried, in order (the last one served, unless the call failed). */
    private List<String> attempted;
    /** Cost of the call from the token usage and the price of the serving deployment / model; null when unpriced. */
    private Double cost;
    /** Public model group (or requested name) the call was routed under (set by the gateway). */
    private String modelGroup;
    /** Duration of the whole gateway call in ms (set by the gateway). */
    private Long durationMs;
    /** True when the response came from the response cache (no provider was called; cost 0). */
    private boolean cacheHit;
    /** Cache key of the request when the response cache applied to it (hit or store), else null. */
    private String cacheKey;
    /** Deployments of the group at pick time with their status (opt-in routing summary); null otherwise. */
    private List<java.util.Map<String, String>> candidates;
    /** Selection strategy of the group at pick time (opt-in routing summary); null otherwise. */
    private String strategy;
    /** Complexity router only: baseline cost (hardest tier's priciest model) minus {@code cost}; null otherwise. */
    private Double savings;
    /** Semantic cache hit only: cosine similarity of the prompt to the cached one (LiteLLM {@code semantic-similarity}); null otherwise. */
    private Double semanticSimilarity;
    /** The upstream {@code chat.completion} body as received, set by a wire deployment for a request carrying a wire body; null otherwise. */
    private java.util.Map<String, Object> wireBody;

    public LlmChatResponse(String id, String provider, String model, List<LlmChoice> choices, LlmUsage usage,
            Instant createdAt, String servedBy, int fallbackDepth, int retries, List<String> attempted, Double cost,
            String modelGroup, Long durationMs, boolean cacheHit, String cacheKey,
            List<java.util.Map<String, String>> candidates, String strategy, Double savings, Double semanticSimilarity) {
        this(id, provider, model, choices, usage, createdAt, servedBy, fallbackDepth, retries, attempted, cost,
                modelGroup, durationMs, cacheHit, cacheKey, candidates, strategy, savings, semanticSimilarity, null);
    }

    public LlmChatResponse(String id, String provider, String model, List<LlmChoice> choices, LlmUsage usage,
            Instant createdAt, String servedBy, int fallbackDepth, int retries, List<String> attempted, Double cost,
            String modelGroup, Long durationMs, boolean cacheHit, String cacheKey,
            List<java.util.Map<String, String>> candidates, String strategy, Double savings) {
        this(id, provider, model, choices, usage, createdAt, servedBy, fallbackDepth, retries, attempted, cost,
                modelGroup, durationMs, cacheHit, cacheKey, candidates, strategy, savings, null);
    }

    public LlmChatResponse(String id, String provider, String model, List<LlmChoice> choices,
            LlmUsage usage, Instant createdAt) {
        this(id, provider, model, choices, usage, createdAt, null, 0, 0, null, null, null, null, false, null, null, null);
    }

    public LlmChatResponse(String id, String provider, String model, List<LlmChoice> choices, LlmUsage usage,
            Instant createdAt, String servedBy, int fallbackDepth, int retries, List<String> attempted, Double cost,
            String modelGroup, Long durationMs, boolean cacheHit, String cacheKey,
            List<java.util.Map<String, String>> candidates, String strategy) {
        this(id, provider, model, choices, usage, createdAt, servedBy, fallbackDepth, retries, attempted, cost,
                modelGroup, durationMs, cacheHit, cacheKey, candidates, strategy, null);
    }

    /** Shallow copy (choices / usage shared: treated as immutable once built). */
    public LlmChatResponse copy() {
        return new LlmChatResponse(id, provider, model, choices, usage, createdAt, servedBy, fallbackDepth, retries,
                attempted, cost, modelGroup, durationMs, cacheHit, cacheKey, candidates, strategy, savings, semanticSimilarity, wireBody);
    }

    public String firstContent() {
        if (choices == null || choices.isEmpty())
            return "";
        LlmMessage msg = choices.get(0).getMessage();
        return msg != null ? msg.getContent() : "";
    }

    public String finishReason() {
        if (choices == null || choices.isEmpty())
            return null;
        return choices.get(0).getFinishReason();
    }
}
