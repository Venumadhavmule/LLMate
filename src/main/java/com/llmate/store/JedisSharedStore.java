package com.llmate.store;

import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.RedisClusterClient;
import redis.clients.jedis.RedisClient;
import redis.clients.jedis.JedisPubSub;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.params.SetParams;
import redis.clients.jedis.resps.ScanResult;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * {@link SharedStore} on Redis through Jedis' {@link UnifiedJedis} (standalone, or cluster when built from nodes).
 * Plain commands where one command is enough; small Lua scripts (one key each, so cluster safe) for the atomic
 * counter operations. Needs the optional {@code redis.clients:jedis} jar.
 */
public final class JedisSharedStore implements SharedStore {

    private static final String INCREMENT = """
            local v = redis.call('INCRBYFLOAT', KEYS[1], ARGV[1])
            if ARGV[2] ~= '' and redis.call('PTTL', KEYS[1]) == -1 then redis.call('PEXPIRE', KEYS[1], ARGV[2]) end
            return v""";

    private static final String FLOOR = """
            local cur = tonumber(redis.call('GET', KEYS[1]) or '0')
            local v = cur + tonumber(ARGV[1])
            if v < 0 then v = 0 end
            local s
            if v == math.floor(v) then s = string.format('%d', v) else s = string.format('%.17g', v) end
            local ttl = redis.call('PTTL', KEYS[1])
            redis.call('SET', KEYS[1], s, 'KEEPTTL')
            if ttl < 0 and ARGV[2] ~= '' then redis.call('PEXPIRE', KEYS[1], ARGV[2]) end
            return s""";

    private static final String IF_BELOW = """
            local cur = tonumber(redis.call('GET', KEYS[1]) or '0')
            if cur + tonumber(ARGV[1]) > tonumber(ARGV[2]) then
              return {0, tostring(cur)}
            end
            local v = redis.call('INCRBYFLOAT', KEYS[1], ARGV[1])
            if ARGV[3] ~= '' and redis.call('PTTL', KEYS[1]) == -1 then redis.call('PEXPIRE', KEYS[1], ARGV[3]) end
            return {1, v}""";

    private static final String COMPARE_AND_DELETE = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0""";

    /** Sets {@code ARGV[2]} (with ttl {@code ARGV[3]}, if any) only while the key still holds {@code ARGV[1]}. */
    private static final String COMPARE_AND_SET = """
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            if ARGV[3] ~= '' then redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3]) else redis.call('SET', KEYS[1], ARGV[2]) end
            return 1""";

    private final UnifiedJedis jedis;
    private final boolean owns;

    public JedisSharedStore(UnifiedJedis jedis, boolean closeWithStore) {
        this.jedis = jedis;
        this.owns = closeWithStore;
    }

    /** Standalone from a {@code redis://[:password@]host:port[/db]} URL (also {@code rediss://}). */
    public static JedisSharedStore fromUrl(String url) {
        return new JedisSharedStore(RedisClient.create(java.net.URI.create(url)), true);
    }

    /** Cluster from {@code host:port} nodes. */
    public static JedisSharedStore cluster(Collection<String> nodes) {
        Set<HostAndPort> set = new HashSet<>();
        nodes.forEach(n -> set.add(HostAndPort.from(n.trim())));
        return new JedisSharedStore(RedisClusterClient.create(set), true);
    }

    private static <T> T run(Supplier<T> op) {
        try {
            return op.get();
        } catch (RuntimeException e) {
            if (e instanceof SharedStoreException || e instanceof UnsupportedOperationException) {
                throw e;
            }
            throw new SharedStoreException("redis: " + e.getMessage(), e);
        }
    }

    private static String ms(Duration ttl) {
        return ttl == null ? "" : Long.toString(Math.max(1, ttl.toMillis()));
    }

    private static double num(Object o) {
        return Double.parseDouble(String.valueOf(o));
    }

    private Object eval(String script, String key, String... args) {
        return jedis.eval(script, List.of(key), List.of(args));
    }

    @Override
    public Optional<String> get(String key) {
        return run(() -> Optional.ofNullable(jedis.get(key)));
    }

    @Override
    public Map<String, String> getMany(Collection<String> keys) {
        if (keys.isEmpty()) {
            return Map.of();
        }
        return run(() -> {
            List<String> ks = new ArrayList<>(keys);
            List<String> vs = jedis.mget(ks.toArray(new String[0]));
            Map<String, String> out = new HashMap<>();
            for (int i = 0; i < ks.size(); i++) {
                if (vs.get(i) != null) {
                    out.put(ks.get(i), vs.get(i));
                }
            }
            return out;
        });
    }

    @Override
    public void set(String key, String value, Duration ttl) {
        run(() -> {
            if (ttl == null) {
                jedis.set(key, value);
            } else {
                jedis.set(key, value, SetParams.setParams().px(Math.max(1, ttl.toMillis())));
            }
            return null;
        });
    }

    @Override
    public boolean setIfAbsent(String key, String value, Duration ttl) {
        return run(() -> {
            SetParams p = SetParams.setParams().nx();
            if (ttl != null) {
                p.px(Math.max(1, ttl.toMillis()));
            }
            return "OK".equals(jedis.set(key, value, p));
        });
    }

    @Override
    public boolean delete(String key) {
        return run(() -> jedis.del(key) > 0);
    }

    @Override
    public double increment(String key, double delta, Duration ttl) {
        return run(() -> num(eval(INCREMENT, key, Double.toString(delta), ms(ttl))));
    }

    @Override
    public double incrementWithFloor(String key, double delta, Duration ttl) {
        return run(() -> num(eval(FLOOR, key, Double.toString(delta), ms(ttl))));
    }

    @Override
    public Increment incrementIfBelow(String key, double delta, double limit, Duration ttl) {
        return run(() -> {
            List<?> r = (List<?>) eval(IF_BELOW, key, Double.toString(delta), Double.toString(limit), ms(ttl));
            return new Increment(((Number) r.get(0)).intValue() == 1, num(r.get(1)));
        });
    }

    @Override
    public String claim(String key, String candidate, Duration ttl, Predicate<String> stillEligible) {
        return run(() -> {
            for (int attempt = 0; attempt < 8; attempt++) {
                String current = jedis.get(key);
                if (current == null) {
                    SetParams p = SetParams.setParams().nx();
                    if (ttl != null) {
                        p.px(Math.max(1, ttl.toMillis()));
                    }
                    if ("OK".equals(jedis.set(key, candidate, p))) {
                        return candidate;
                    }
                    continue;
                }
                String next = stillEligible.test(current) ? current : candidate;
                Object done = eval(COMPARE_AND_SET, key, current, next, ms(ttl));
                if (((Number) done).intValue() == 1) {
                    return next;
                }
            }
            throw new SharedStoreException("redis: claim lost the race 8 times on " + key, false);
        });
    }

    @Override
    public boolean compareAndSet(String key, String expected, String next, Duration ttl) {
        return run(() -> {
            if (expected == null) {
                SetParams p = SetParams.setParams().nx();
                if (ttl != null) {
                    p.px(Math.max(1, ttl.toMillis()));
                }
                return "OK".equals(jedis.set(key, next, p));
            }
            return ((Number) eval(COMPARE_AND_SET, key, expected, next, ms(ttl))).intValue() == 1;
        });
    }

    @Override
    public boolean compareAndDelete(String key, String expected) {
        return run(() -> ((Number) eval(COMPARE_AND_DELETE, key, expected)).intValue() == 1);
    }

    @Override
    public Optional<Duration> ttl(String key) {
        return run(() -> {
            long ms = jedis.pttl(key);
            return ms < 0 ? Optional.<Duration>empty() : Optional.of(Duration.ofMillis(ms));
        });
    }

    @Override
    public boolean expire(String key, Duration ttl) {
        return run(() -> jedis.pexpire(key, Math.max(1, ttl.toMillis())) == 1);
    }

    @Override
    public boolean ping() {
        try {
            return "PONG".equalsIgnoreCase(jedis.ping());
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.PUB_SUB, Capability.SCAN);
    }

    @Override
    public long publish(String channel, String message) {
        return run(() -> jedis.publish(channel, message));
    }

    @Override
    public Subscription subscribe(String channel, Consumer<String> listener) {
        JedisPubSub sub = new JedisPubSub() {
            @Override
            public void onMessage(String ch, String message) {
                listener.accept(message);
            }
        };
        Thread t = new Thread(() -> {
            try {
                jedis.subscribe(sub, channel);
            } catch (RuntimeException ignored) {
                // connection lost: the subscription simply ends, the feature falls back to polling
            }
        }, "llmate-store-subscriber");
        t.setDaemon(true);
        t.start();
        return () -> {
            try {
                sub.unsubscribe();
            } catch (RuntimeException ignored) {
                // already closed
            }
        };
    }

    @Override
    public Collection<String> scan(String prefix) {
        return run(() -> {
            Set<String> out = new HashSet<>();
            String cursor = ScanParams.SCAN_POINTER_START;
            ScanParams params = new ScanParams().match(prefix + "*").count(500);
            do {
                ScanResult<String> r = jedis.scan(cursor, params);
                out.addAll(r.getResult());
                cursor = r.getCursor();
            } while (!ScanParams.SCAN_POINTER_START.equals(cursor));
            return out;
        });
    }

    @Override
    public void close() {
        if (owns) {
            jedis.close();
        }
    }
}
