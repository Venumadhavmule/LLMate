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
    /** OpenAI {@code dimensions}: size of the returned vectors (text-embedding-3 and later); null = model default. */
    private Integer dimensions;
    /** OpenAI {@code user}: end-user identifier forwarded to the provider. */
    private String user;
    /** The caller's request body as received on {@code /v1/embeddings}: an {@code openai-passthrough} deployment forwards it as is (model replaced). Null otherwise. */
    private java.util.Map<String, Object> wireBody;

    public LlmEmbeddingRequest(String provider, String model, List<String> inputs, String tenantId, String sessionId,
            Integer dimensions, String user) {
        this(provider, model, inputs, tenantId, sessionId, dimensions, user, null);
    }

    public LlmEmbeddingRequest(String provider, String model, List<String> inputs, String tenantId, String sessionId) {
        this(provider, model, inputs, tenantId, sessionId, null, null);
    }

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
