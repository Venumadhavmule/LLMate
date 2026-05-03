package com.llmate.dto;

import com.llmate.model.LlmEmbeddingResponse;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EmbeddingResponseDto {
    private String provider;
    private String model;
    private int count;
    private int dimensions;
    private List<float[]> embeddings;

    public static EmbeddingResponseDto from(LlmEmbeddingResponse r) {
        return new EmbeddingResponseDto(
                r.getProvider(),
                r.getModel(),
                r.getEmbeddings().size(),
                r.dimensions(),
                r.getEmbeddings());
    }
}
