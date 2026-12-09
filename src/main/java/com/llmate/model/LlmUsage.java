package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmUsage {
    private int promptTokens;
    private int completionTokens;
    private int totalTokens;
    /** Prompt tokens served from the provider's prompt cache (a subset of {@code promptTokens}). */
    private int cachedTokens;
    /** Prompt tokens written to the provider's prompt cache (a subset of {@code promptTokens}). */
    private int cacheCreationTokens;
    /** Completion tokens spent on reasoning (a subset of {@code completionTokens}). */
    private int reasoningTokens;
    /** Cost (USD) the provider reported with the response (OpenRouter-style {@code usage.cost}); null when absent. */
    private Double reportedCost;

    public LlmUsage(int promptTokens, int completionTokens, int totalTokens, int cachedTokens, int cacheCreationTokens,
            int reasoningTokens) {
        this(promptTokens, completionTokens, totalTokens, cachedTokens, cacheCreationTokens, reasoningTokens, null);
    }

    public LlmUsage(int promptTokens, int completionTokens, int totalTokens, int cachedTokens, int cacheCreationTokens) {
        this(promptTokens, completionTokens, totalTokens, cachedTokens, cacheCreationTokens, 0);
    }

    public LlmUsage(int promptTokens, int completionTokens, int totalTokens) {
        this(promptTokens, completionTokens, totalTokens, 0, 0);
    }

    public static LlmUsage of(int prompt, int completion) {
        return new LlmUsage(prompt, completion, prompt + completion);
    }

    public static LlmUsage empty() {
        return new LlmUsage(0, 0, 0);
    }
}
