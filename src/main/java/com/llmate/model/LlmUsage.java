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

    public static LlmUsage of(int prompt, int completion) {
        return new LlmUsage(prompt, completion, prompt + completion);
    }

    public static LlmUsage empty() {
        return new LlmUsage(0, 0, 0);
    }
}
