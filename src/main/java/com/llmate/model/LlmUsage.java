package com.llmate.model;

/**
 * Token usage statistics returned with a model response.
 */
public record LlmUsage(int promptTokens, int completionTokens, int totalTokens) {

    public static LlmUsage of(int prompt, int completion) {
        return new LlmUsage(prompt, completion, prompt + completion);
    }

    public static LlmUsage empty() {
        return new LlmUsage(0, 0, 0);
    }
}
