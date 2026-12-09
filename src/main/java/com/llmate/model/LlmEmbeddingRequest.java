package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Objects;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmEmbeddingRequest {
    private String provider;
    private String model;
    private List<String> inputs;
    private String tenantId;
    /** Optional session id: pins the session to one deployment of the group, as for chat (LiteLLM deployment affinity). */
    private String sessionId;

    public LlmEmbeddingRequest(String provider, String model, List<String> inputs, String tenantId) {
        this(provider, model, inputs, tenantId, null);
    }

    public static LlmEmbeddingRequest of(String provider, String model, List<String> inputs) {
        return new LlmEmbeddingRequest(provider, model, List.copyOf(inputs), null);
    }

    public static LlmEmbeddingRequest single(String provider, String model, String input) {
        return new LlmEmbeddingRequest(provider, model, List.of(input), null);
    }
}
