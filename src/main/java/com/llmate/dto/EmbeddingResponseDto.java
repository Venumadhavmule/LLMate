package com.llmate.dto;

import com.llmate.model.LlmEmbeddingResponse;

import java.util.List;

public record EmbeddingResponseDto(
        String provider,
        String model,
        int count,
        int dimensions,
        List<float[]> embeddings
) {
    public static EmbeddingResponseDto from(LlmEmbeddingResponse r) {
        return new EmbeddingResponseDto(
            r.provider(), r.model(),
            r.embeddings().size(),
            r.dimensions(),
            r.embeddings()
        );
    }
}
