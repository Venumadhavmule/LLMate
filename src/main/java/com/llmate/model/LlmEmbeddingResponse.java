package com.llmate.model;

import java.util.List;

/**
 * Response containing float vector embeddings for each input string.
 */
public record LlmEmbeddingResponse(
        String provider,
        String model,
        List<float[]> embeddings,
        LlmUsage usage
) {
    /** Dimension size of the embedding vectors. */
    public int dimensions() {
        return embeddings.isEmpty() ? 0 : embeddings.get(0).length;
    }

    /** First (and typically only) embedding vector. */
    public float[] firstEmbedding() {
        return embeddings.isEmpty() ? new float[0] : embeddings.get(0);
    }
}
