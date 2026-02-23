package com.llmate.model;

import java.util.List;
import java.util.Objects;

/**
 * Request to generate vector embeddings for one or more input strings.
 */
public record LlmEmbeddingRequest(
        String provider,
        String model,
        List<String> inputs,
        String tenantId
) {
    public LlmEmbeddingRequest {
        Objects.requireNonNull(inputs, "inputs must not be null");
        if (inputs.isEmpty()) throw new IllegalArgumentException("inputs must not be empty");
        inputs = List.copyOf(inputs);
    }

    public static LlmEmbeddingRequest of(String provider, String model, List<String> inputs) {
        return new LlmEmbeddingRequest(provider, model, inputs, null);
    }

    public static LlmEmbeddingRequest single(String provider, String model, String input) {
        return new LlmEmbeddingRequest(provider, model, List.of(input), null);
    }
}
