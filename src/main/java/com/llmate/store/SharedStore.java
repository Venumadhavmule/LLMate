package com.llmate.store;

import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * State shared by several LLMate instances (cooldowns, usage windows, pins, locks, response cache).
 * Operations are <em>semantic</em> and each one is atomic, so that a Redis implementation (one command or a small
 * script) and a SQL implementation (one conditional statement) can both honour them. Values are strings (callers
 * encode JSON); counters are doubles kept in the same key space and read back by {@link #get(String)} as text.
 *
 * <p>A {@code ttl} of null means "no expiry". Implementations throw {@link SharedStoreException} when the backend
 * fails; they never return a wrong answer for a failure (a failed read is not a miss). Thread-safe.
 */
public interface SharedStore extends AutoCloseable {

    /** Optional abilities of a backend; a feature that needs one falls back when it is absent. */
    enum Capability { PUB_SUB, SCAN }

    /** Result of {@link #incrementIfBelow}: whether the increment was applied and the total after the call. */
    record Increment(boolean accepted, double total) { }

    /** Cancels a subscription. */
    interface Subscription extends AutoCloseable {
        @Override
        void close();
    }

    Optional<String> get(String key);

    /** The values of the keys that exist; absent keys are not in the map. */
    Map<String, String> getMany(Collection<String> keys);

    void set(String key, String value, Duration ttl);

    /** Sets only when the key is absent (lock, claim). True when this call created it. */
    boolean setIfAbsent(String key, String value, Duration ttl);

    /** True when the key existed. */
    boolean delete(String key);

    /**
     * Adds {@code delta} and returns the new total. The ttl is applied only when the key is new or has no expiry,
     * never refreshed: a counter is a fixed window that starts at its first write.
     */
    double increment(String key, double delta, Duration ttl);

    /** As {@link #increment} but the total never goes below zero (in-flight counters whose key expired). */
    double incrementWithFloor(String key, double delta, Duration ttl);

    /**
     * Applies {@code delta} only when the total stays at or under {@code limit} (hard rpm / tpm reservation).
     * A rejected call changes nothing.
     */
    Increment incrementIfBelow(String key, double delta, double limit, Duration ttl);

    /**
     * Session pin: when the key is absent, stores {@code candidate}; when present and {@code stillEligible} accepts the
     * current value, keeps it and extends its ttl; otherwise replaces it by {@code candidate}. Returns the value now stored.
     */
    String claim(String key, String candidate, Duration ttl, Predicate<String> stillEligible);

    /**
     * Optimistic update: stores {@code next} only when the key currently holds {@code expected} ({@code null} = the key is
     * absent). True when it was stored; false when another writer got there first (re-read and retry). The ttl is set on
     * every successful write (null = none).
     */
    boolean compareAndSet(String key, String expected, String next, Duration ttl);

    /** Deletes the key only when it still holds {@code expected} (lock release). True when deleted. */
    boolean compareAndDelete(String key, String expected);

    /** Remaining ttl; empty when the key is absent or has none. */
    Optional<Duration> ttl(String key);

    /** Sets the ttl of an existing key. True when the key exists. */
    boolean expire(String key, Duration ttl);

    /** Cheap liveness probe. */
    boolean ping();

    default Set<Capability> capabilities() {
        return Set.of();
    }

    /** Needs {@link Capability#PUB_SUB}. Returns the number of receivers when the backend knows it, else 0. */
    default long publish(String channel, String message) {
        throw new UnsupportedOperationException("publish");
    }

    /** Needs {@link Capability#PUB_SUB}. */
    default Subscription subscribe(String channel, Consumer<String> listener) {
        throw new UnsupportedOperationException("subscribe");
    }

    /** Needs {@link Capability#SCAN}: the live keys that start with {@code prefix}. */
    default Collection<String> scan(String prefix) {
        throw new UnsupportedOperationException("scan");
    }

    @Override
    default void close() {
    }
}
