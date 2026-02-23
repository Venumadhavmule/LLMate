package com.llmate.dto;

import java.util.List;

public record EmbeddingRequestDto(
        String provider,
        String model,
        List<String> inputs,
        String tenantId
) {}
