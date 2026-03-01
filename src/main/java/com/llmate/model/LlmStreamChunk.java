package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmStreamChunk {
    private String id;
    private String provider;
    private String model;
    private String deltaContent;
    private boolean finished;
    private LlmUsage usage;

    public static LlmStreamChunk token(String id, String provider, String model, String delta) {
        return new LlmStreamChunk(id, provider, model, delta, false, null);
    }

    public static LlmStreamChunk done(String id, String provider, String model, LlmUsage usage) {
        return new LlmStreamChunk(id, provider, model, "", true, usage);
    }
}
