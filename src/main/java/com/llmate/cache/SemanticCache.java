package com.llmate.cache;

import com.llmate.model.LlmChatResponse;

import java.time.Duration;
import java.util.Optional;

/**
 * Semantic cache SPI (LiteLLM semantic caches): finds a cached response whose prompt embedding is close to the request's.
 * {@code scope} separates requests that differ in anything but the prompt (see {@link CacheKeys#chatScope}).
 * Implementations are thread-safe and return defensive copies.
 */
public interface SemanticCache {

    /** A cached response and the cosine similarity of its prompt to the looked-up one. */
    record Hit(LlmChatResponse response, double similarity) { }

    /** The most similar live entry of {@code scope} with similarity at least {@code threshold}. */
    Optional<Hit> lookup(String scope, float[] vector, double threshold);

    void store(String scope, float[] vector, LlmChatResponse response, Duration ttl);

    int size();
}
