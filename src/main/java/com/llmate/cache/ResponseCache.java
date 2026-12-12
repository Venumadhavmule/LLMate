package com.llmate.cache;

import java.time.Duration;
import java.util.Optional;

/** Cache SPI (LiteLLM {@code Cache}); implementations must be thread-safe and return defensive copies. */
public interface ResponseCache<V> {

    /** The entry for {@code key} no older than {@code maxAge} (null = any age within its ttl). */
    Optional<V> get(String key, Duration maxAge);

    void put(String key, V value, Duration ttl);

    int size();
}
