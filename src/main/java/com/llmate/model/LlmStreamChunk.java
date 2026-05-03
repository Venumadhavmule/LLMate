package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.util.Map;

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
    private Map<String, Object> providerOptions;

    public static LlmStreamChunk token(String id, String provider, String model, String delta) {
        return new LlmStreamChunk(id, provider, model, delta, false, null, null);
    }

    public static LlmStreamChunk done(String id, String provider, String model, LlmUsage usage) {
        return new LlmStreamChunk(id, provider, model, "", true, usage, null);
    }
}
