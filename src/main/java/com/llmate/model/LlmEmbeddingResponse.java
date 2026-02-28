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

    public int dimensions() {
        return (embeddings == null || embeddings.isEmpty()) ? 0 : embeddings.get(0).length;
    }

    public float[] firstEmbedding() {
        return (embeddings == null || embeddings.isEmpty()) ? new float[0] : embeddings.get(0);
    }
}
