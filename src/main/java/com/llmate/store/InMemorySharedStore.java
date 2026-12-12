package com.llmate.store;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/** Single-process {@link SharedStore}: the default, and the reference the contract test is written against. */
public class InMemorySharedStore implements SharedStore {

    private record Entry(String value, long expiresAt) { // expiresAt 0 = never
        boolean live(long now) {
            return expiresAt == 0 || expiresAt > now;
        }
    }

    private final Map<String, Entry> map = new HashMap<>();
    private final Map<String, List<Consumer<String>>> listeners = new java.util.concurrent.ConcurrentHashMap<>();
    private final LongSupplier clock;

    public InMemorySharedStore() {
        this(System::currentTimeMillis);
    }

    public InMemorySharedStore(LongSupplier clockMillis) {
        this.clock = clockMillis;
    }

    private long expiry(Duration ttl) {
        return ttl == null ? 0 : clock.getAsLong() + Math.max(1, ttl.toMillis());
    }

    private Entry live(String key) {
        Entry e = map.get(key);
        if (e == null) {
            return null;
        }
        if (!e.live(clock.getAsLong())) {
            map.remove(key);
            return null;
        }
        return e;
    }

    /** Text of a counter: "3" for whole numbers, the shortest double otherwise (as Redis prints INCRBYFLOAT). */
    static String format(double v) {
        return v == Math.rint(v) && Math.abs(v) < 1e15 ? Long.toString((long) v) : Double.toString(v);
    }

    private static double number(Entry e) {
        if (e == null) {
            return 0;
        }
        try {
            return Double.parseDouble(e.value());
        } catch (NumberFormatException x) {
            throw new SharedStoreException("value is not a number: " + e.value(), x);
        }
    }

    @Override
    public synchronized Optional<String> get(String key) {
        Entry e = live(key);
        return e == null ? Optional.empty() : Optional.of(e.value());
    }

    @Override
    public synchronized Map<String, String> getMany(Collection<String> keys) {
        Map<String, String> out = new HashMap<>();
        for (String k : keys) {
            Entry e = live(k);
            if (e != null) {
                out.put(k, e.value());
            }
        }
        return out;
    }

    @Override
    public synchronized void set(String key, String value, Duration ttl) {
        map.put(key, new Entry(value, expiry(ttl)));
    }

    @Override
    public synchronized boolean setIfAbsent(String key, String value, Duration ttl) {
        if (live(key) != null) {
            return false;
        }
        map.put(key, new Entry(value, expiry(ttl)));
        return true;
    }

    @Override
    public synchronized boolean delete(String key) {
        return live(key) != null && map.remove(key) != null;
    }

    private double add(String key, double delta, Duration ttl, boolean floor) {
        Entry e = live(key);
        double total = number(e) + delta;
        if (floor && total < 0) {
            total = 0;
        }
        long expires = e != null && e.expiresAt() != 0 ? e.expiresAt() : expiry(ttl);
        map.put(key, new Entry(format(total), expires));
        return total;
    }

    @Override
    public synchronized double increment(String key, double delta, Duration ttl) {
        return add(key, delta, ttl, false);
    }

    @Override
    public synchronized double incrementWithFloor(String key, double delta, Duration ttl) {
        return add(key, delta, ttl, true);
    }

    @Override
    public synchronized Increment incrementIfBelow(String key, double delta, double limit, Duration ttl) {
        double current = number(live(key));
        if (current + delta > limit) {
            return new Increment(false, current);
        }
        return new Increment(true, add(key, delta, ttl, false));
    }

    @Override
    public synchronized String claim(String key, String candidate, Duration ttl, Predicate<String> stillEligible) {
        Entry e = live(key);
        if (e != null && stillEligible.test(e.value())) {
            map.put(key, new Entry(e.value(), expiry(ttl)));
            return e.value();
        }
        map.put(key, new Entry(candidate, expiry(ttl)));
        return candidate;
    }

    @Override
    public synchronized boolean compareAndSet(String key, String expected, String next, Duration ttl) {
        Entry e = live(key);
        if (expected == null ? e != null : e == null || !e.value().equals(expected)) {
            return false;
        }
        map.put(key, new Entry(next, expiry(ttl)));
        return true;
    }

    @Override
    public synchronized boolean compareAndDelete(String key, String expected) {
        Entry e = live(key);
        if (e != null && e.value().equals(expected)) {
            map.remove(key);
            return true;
        }
        return false;
    }

    @Override
    public synchronized Optional<Duration> ttl(String key) {
        Entry e = live(key);
        if (e == null || e.expiresAt() == 0) {
            return Optional.empty();
        }
        return Optional.of(Duration.ofMillis(e.expiresAt() - clock.getAsLong()));
    }

    @Override
    public synchronized boolean expire(String key, Duration ttl) {
        Entry e = live(key);
        if (e == null) {
            return false;
        }
        map.put(key, new Entry(e.value(), expiry(ttl)));
        return true;
    }

    @Override
    public boolean ping() {
        return true;
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.PUB_SUB, Capability.SCAN);
    }

    @Override
    public long publish(String channel, String message) {
        List<Consumer<String>> ls = listeners.getOrDefault(channel, List.of());
        ls.forEach(l -> l.accept(message));
        return ls.size();
    }

    @Override
    public Subscription subscribe(String channel, Consumer<String> listener) {
        listeners.computeIfAbsent(channel, c -> new CopyOnWriteArrayList<>()).add(listener);
        return () -> listeners.getOrDefault(channel, new CopyOnWriteArrayList<>()).remove(listener);
    }

    @Override
    public synchronized Collection<String> scan(String prefix) {
        Set<String> out = new HashSet<>();
        for (String k : new ArrayList<>(map.keySet())) {
            if (k.startsWith(prefix) && live(k) != null) {
                out.add(k);
            }
        }
        return out;
    }
}
