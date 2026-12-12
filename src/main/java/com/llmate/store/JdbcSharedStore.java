package com.llmate.store;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * {@link SharedStore} on any JDBC database (PostgreSQL, H2...). One table {@code llmate_kv(k, v, expires_at)}; every
 * operation is one short transaction that locks the row ({@code SELECT ... FOR UPDATE}) and then updates or inserts it, so
 * no Lua and no vendor syntax is needed. Expiry is lazy: an expired row is treated as absent and overwritten.
 * No pub/sub and no scan capability (a feature that wants them polls instead). Give it a pooled {@link DataSource}
 * in production.
 */
public class JdbcSharedStore implements SharedStore {

    private final DataSource ds;
    private final LongSupplier clock;

    public JdbcSharedStore(DataSource ds) {
        this(ds, System::currentTimeMillis);
    }

    public JdbcSharedStore(DataSource ds, LongSupplier clockMillis) {
        this.ds = ds;
        this.clock = clockMillis;
        try (Connection c = ds.getConnection(); var st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS llmate_kv (k VARCHAR(512) PRIMARY KEY, v TEXT, expires_at BIGINT)");
        } catch (SQLException e) {
            throw new SharedStoreException("cannot create llmate_kv", e);
        }
    }

    private record Row(String value, long expiresAt) { }

    @FunctionalInterface
    private interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    private <T> T tx(Work<T> work) {
        SharedStoreException last = null;
        for (int attempt = 0; attempt < 30; attempt++) {
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                c.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
                try {
                    T r = work.run(c);
                    c.commit();
                    return r;
                } catch (SQLException | RuntimeException e) {
                    c.rollback();
                    throw e;
                }
            } catch (SQLException e) {
                last = new SharedStoreException("jdbc store: " + e.getMessage(), e);
                String state = e.getSQLState();
                // 23xxx integrity (insert race), 40xxx serialization / deadlock, 50200 H2 lock timeout: retry
                if (state == null || !(state.startsWith("23") || state.startsWith("40") || state.equals("50200"))) {
                    throw last;
                }
                try {
                    Thread.sleep(1 + (long) (Math.random() * 5 * (attempt + 1)));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw last;
                }
            }
        }
        throw last;
    }

    private long expiry(Duration ttl) {
        return ttl == null ? 0 : clock.getAsLong() + Math.max(1, ttl.toMillis());
    }

    /** The live row of {@code key}, locked for the rest of the transaction; null when absent or expired. */
    private Row lock(Connection c, String key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT v, expires_at FROM llmate_kv WHERE k = ? FOR UPDATE")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                long exp = rs.getLong(2);
                if (rs.wasNull()) {
                    exp = 0;
                }
                return exp != 0 && exp <= clock.getAsLong() ? null : new Row(rs.getString(1), exp);
            }
        }
    }

    /** Writes the row (update, else insert); an expired leftover is replaced. */
    private void put(Connection c, String key, String value, long expiresAt) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE llmate_kv SET v = ?, expires_at = ? WHERE k = ?")) {
            ps.setString(1, value);
            ps.setLong(2, expiresAt);
            ps.setString(3, key);
            if (ps.executeUpdate() > 0) {
                return;
            }
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO llmate_kv (k, v, expires_at) VALUES (?, ?, ?)")) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.setLong(3, expiresAt);
            ps.executeUpdate();
        }
    }

    private void remove(Connection c, String key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM llmate_kv WHERE k = ?")) {
            ps.setString(1, key);
            ps.executeUpdate();
        }
    }

    private static double number(Row r) {
        if (r == null) {
            return 0;
        }
        try {
            return Double.parseDouble(r.value());
        } catch (NumberFormatException x) {
            throw new SharedStoreException("value is not a number: " + r.value(), x);
        }
    }

    @Override
    public Optional<String> get(String key) {
        return tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT v, expires_at FROM llmate_kv WHERE k = ?")) {
                ps.setString(1, key);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.<String>empty();
                    }
                    long exp = rs.getLong(2);
                    return exp != 0 && exp <= clock.getAsLong() ? Optional.<String>empty() : Optional.of(rs.getString(1));
                }
            }
        });
    }

    @Override
    public Map<String, String> getMany(Collection<String> keys) {
        Map<String, String> out = new HashMap<>();
        for (String k : new ArrayList<>(keys)) {
            get(k).ifPresent(v -> out.put(k, v));
        }
        return out;
    }

    @Override
    public void set(String key, String value, Duration ttl) {
        tx(c -> {
            lock(c, key);
            put(c, key, value, expiry(ttl));
            return null;
        });
    }

    @Override
    public boolean setIfAbsent(String key, String value, Duration ttl) {
        return tx(c -> {
            if (lock(c, key) != null) {
                return false;
            }
            put(c, key, value, expiry(ttl));
            return true;
        });
    }

    @Override
    public boolean delete(String key) {
        return tx(c -> {
            boolean existed = lock(c, key) != null;
            remove(c, key);
            return existed;
        });
    }

    private double add(String key, double delta, Duration ttl, boolean floor) {
        return tx(c -> {
            Row r = lock(c, key);
            double total = number(r) + delta;
            if (floor && total < 0) {
                total = 0;
            }
            put(c, key, InMemorySharedStore.format(total), r != null && r.expiresAt() != 0 ? r.expiresAt() : expiry(ttl));
            return total;
        });
    }

    @Override
    public double increment(String key, double delta, Duration ttl) {
        return add(key, delta, ttl, false);
    }

    @Override
    public double incrementWithFloor(String key, double delta, Duration ttl) {
        return add(key, delta, ttl, true);
    }

    @Override
    public Increment incrementIfBelow(String key, double delta, double limit, Duration ttl) {
        return tx(c -> {
            Row r = lock(c, key);
            double current = number(r);
            if (current + delta > limit) {
                return new Increment(false, current);
            }
            double total = current + delta;
            put(c, key, InMemorySharedStore.format(total), r != null && r.expiresAt() != 0 ? r.expiresAt() : expiry(ttl));
            return new Increment(true, total);
        });
    }

    @Override
    public String claim(String key, String candidate, Duration ttl, Predicate<String> stillEligible) {
        return tx(c -> {
            Row r = lock(c, key);
            String keep = r != null && stillEligible.test(r.value()) ? r.value() : candidate;
            put(c, key, keep, expiry(ttl));
            return keep;
        });
    }

    @Override
    public boolean compareAndSet(String key, String expected, String next, Duration ttl) {
        return tx(c -> {
            Row r = lock(c, key);
            if (expected == null ? r != null : r == null || !r.value().equals(expected)) {
                return false;
            }
            put(c, key, next, expiry(ttl));
            return true;
        });
    }

    @Override
    public boolean compareAndDelete(String key, String expected) {
        return tx(c -> {
            Row r = lock(c, key);
            if (r != null && r.value().equals(expected)) {
                remove(c, key);
                return true;
            }
            return false;
        });
    }

    @Override
    public Optional<Duration> ttl(String key) {
        return tx(c -> {
            Row r = lock(c, key);
            return r == null || r.expiresAt() == 0 ? Optional.<Duration>empty()
                    : Optional.of(Duration.ofMillis(r.expiresAt() - clock.getAsLong()));
        });
    }

    @Override
    public boolean expire(String key, Duration ttl) {
        return tx(c -> {
            Row r = lock(c, key);
            if (r == null) {
                return false;
            }
            put(c, key, r.value(), expiry(ttl));
            return true;
        });
    }

    @Override
    public boolean ping() {
        try (Connection c = ds.getConnection()) {
            return c.isValid(2);
        } catch (SQLException e) {
            return false;
        }
    }
}
