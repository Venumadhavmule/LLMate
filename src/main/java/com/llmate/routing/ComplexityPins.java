package com.llmate.routing;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Session pins of the complexity router (LiteLLM {@code session_affinity}): the tier chosen on a session's first turn,
 * reused for the later turns. An entry expires after the idle TTL and is refreshed on each use. In process only: a
 * fleet re-classifies a session that lands on another instance.
 */
final class ComplexityPins {

    private record Pin(ComplexityRouter.Tier tier, long expiresAt) { }

    private static final int MAX = 10_000;

    private final ConcurrentHashMap<String, Pin> pins = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    ComplexityPins(LongSupplier clock) {
        this.clock = clock;
    }

    /** The live pin of {@code session} (its TTL restarts), or null. */
    ComplexityRouter.Tier get(String session, Duration ttl) {
        Pin p = pins.get(session);
        if (p == null) {
            return null;
        }
        long now = clock.getAsLong();
        if (p.expiresAt() <= now) {
            pins.remove(session, p);
            return null;
        }
        pins.put(session, new Pin(p.tier(), now + ttl.toMillis()));
        return p.tier();
    }

    void put(String session, ComplexityRouter.Tier tier, Duration ttl) {
        long now = clock.getAsLong();
        if (pins.size() >= MAX) {
            pins.values().removeIf(p -> p.expiresAt() <= now);
            if (pins.size() >= MAX) {
                pins.clear();
            }
        }
        pins.put(session, new Pin(tier, now + ttl.toMillis()));
    }
}
