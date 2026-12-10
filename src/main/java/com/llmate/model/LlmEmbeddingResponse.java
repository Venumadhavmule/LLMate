package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmEmbeddingResponse {
    private String provider;
    private String model;
    private List<float[]> embeddings;
    private LlmUsage usage;
    /** The upstream body of a raw call, returned to the caller as is; null for adapted answers. */
    private java.util.Map<String, Object> wireBody;

    public LlmEmbeddingResponse(String provider, String model, List<float[]> embeddings, LlmUsage usage) {
        this(provider, model, embeddings, usage, null);
    }

    public int dimensions() {
        return (embeddings == null || embeddings.isEmpty()) ? 0 : embeddings.get(0).length;
    }

    public float[] firstEmbedding() {
        return (embeddings == null || embeddings.isEmpty()) ? new float[0] : embeddings.get(0);
    }
}
