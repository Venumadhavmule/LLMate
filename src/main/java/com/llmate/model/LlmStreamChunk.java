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
    /** Tool calls carried by this chunk (null = none). */
    private java.util.List<LlmToolCall> toolCalls;
    /** Provider's finish reason on the final chunk ({@code stop}, {@code length}, {@code tool_calls}, ...); null = unknown. */
    private String finishReason;
    /** The raw {@code data:} JSON of the upstream frame, set by a wire deployment for a request carrying a wire body; null otherwise. */
    private String wireData;

    public LlmStreamChunk(String id, String provider, String model, String deltaContent, boolean finished,
                          LlmUsage usage, Map<String, Object> providerOptions, java.util.List<LlmToolCall> toolCalls,
                          String finishReason) {
        this(id, provider, model, deltaContent, finished, usage, providerOptions, toolCalls, finishReason, null);
    }

    public LlmStreamChunk(String id, String provider, String model, String deltaContent, boolean finished,
                          LlmUsage usage, Map<String, Object> providerOptions) {
        this(id, provider, model, deltaContent, finished, usage, providerOptions, null, null);
    }

    public LlmStreamChunk(String id, String provider, String model, String deltaContent, boolean finished,
                          LlmUsage usage, Map<String, Object> providerOptions, java.util.List<LlmToolCall> toolCalls) {
        this(id, provider, model, deltaContent, finished, usage, providerOptions, toolCalls, null);
    }

    public static LlmStreamChunk token(String id, String provider, String model, String delta) {
        return new LlmStreamChunk(id, provider, model, delta, false, null, null);
    }

    public static LlmStreamChunk done(String id, String provider, String model, LlmUsage usage) {
        return new LlmStreamChunk(id, provider, model, "", true, usage, null);
    }
}
