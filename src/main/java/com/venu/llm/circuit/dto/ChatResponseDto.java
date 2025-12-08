package com.venu.llm.circuit.dto;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class ChatResponseDto {

    private String provider;
    private String model;
    private String content;

    private long latencyMs;
    private String requestId;

    private Integer promptTokens;
    private Integer completionTokens;
    private Integer totalTokens;
    private Integer thoughtsTokens;
    private String modelVersion;
}
