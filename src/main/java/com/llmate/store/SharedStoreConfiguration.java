package com.llmate.store;

import com.llmate.config.LlmateProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Locale;

/**
 * Builds the one {@link SharedStore} of the application from {@code llmate.store.*}: {@code memory} (default),
 * {@code redis} (needs the optional Jedis jar) or {@code custom} (a {@link SharedStoreBackend} bean), always behind a
 * {@link GuardedStore}. Features ask for {@code SharedStore} and cannot tell which backend serves them.
 */
@Configuration
public class SharedStoreConfiguration {

    public GuardedStore sharedStore(LlmateProperties props, ObjectProvider<SharedStoreBackend> custom) {
        return sharedStore(props, custom, null);
    }

    @Bean(destroyMethod = "close")
    public GuardedStore sharedStore(LlmateProperties props, ObjectProvider<SharedStoreBackend> custom,
                                    ObjectProvider<javax.sql.DataSource> dataSource) {
        LlmateProperties.StoreConfig c = props.getStore();
        String type = c.getType() == null ? "memory" : c.getType().toLowerCase(Locale.ROOT);
        SharedStore backend = switch (type) {
            case "memory" -> new InMemorySharedStore();
            case "redis" -> RedisFactory.create(c.getRedis());
            case "jdbc" -> new JdbcSharedStore(jdbcDataSource(c.getJdbc(), dataSource));
            case "custom" -> {
                SharedStoreBackend b = custom.getIfAvailable();
                if (b == null) {
                    throw new IllegalStateException("llmate.store.type=custom needs a SharedStoreBackend bean");
                }
                yield b.create(c);
            }
            default -> throw new IllegalStateException(
                    "llmate.store.type '" + c.getType() + "' is unknown, supported: memory, redis, jdbc, custom");
        };
        return new GuardedStore(backend, c.getNamespace(), c.getBreakerFailureThreshold(),
                c.getBreakerRecoveryTimeout(), System::currentTimeMillis);
    }

    /** The URL of {@code llmate.store.jdbc} (no pool: one connection per operation), else the application's DataSource. */
    static javax.sql.DataSource jdbcDataSource(LlmateProperties.JdbcStoreConfig j, ObjectProvider<javax.sql.DataSource> beans) {
        if (j.getUrl() != null && !j.getUrl().isBlank()) {
            return new DriverManagerDataSource(j.getUrl(), j.getUser(), j.getPassword());
        }
        javax.sql.DataSource ds = beans == null ? null : beans.getIfAvailable();
        if (ds == null) {
            throw new IllegalStateException("llmate.store.type=jdbc needs llmate.store.jdbc.url or a DataSource bean");
        }
        return ds;
    }

    /** A pool-less DataSource on a JDBC URL (one connection per operation). */
    public static javax.sql.DataSource dataSource(String url, String user, String password) {
        return new DriverManagerDataSource(url, user, password);
    }

    private record DriverManagerDataSource(String url, String user, String password) implements javax.sql.DataSource {
        @Override public java.sql.Connection getConnection() throws java.sql.SQLException {
            return user == null ? java.sql.DriverManager.getConnection(url) : java.sql.DriverManager.getConnection(url, user, password);
        }
        @Override public java.sql.Connection getConnection(String u, String p) throws java.sql.SQLException {
            return java.sql.DriverManager.getConnection(url, u, p);
        }
        @Override public java.io.PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(java.io.PrintWriter out) { }
        @Override public void setLoginTimeout(int seconds) { }
        @Override public int getLoginTimeout() { return 0; }
        @Override public java.util.logging.Logger getParentLogger() { return java.util.logging.Logger.getGlobal(); }
        @Override public <T> T unwrap(Class<T> iface) throws java.sql.SQLException { throw new java.sql.SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }

    /** Isolated so the Jedis classes are loaded only when {@code type=redis}. */
    private static final class RedisFactory {
        static SharedStore create(LlmateProperties.RedisStoreConfig r) {
            try {
                Class.forName("redis.clients.jedis.UnifiedJedis");
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("llmate.store.type=redis needs redis.clients:jedis on the classpath", e);
            }
            return r.getClusterNodes().isEmpty() ? JedisSharedStore.fromUrl(r.getUrl())
                    : JedisSharedStore.cluster(r.getClusterNodes());
        }
    }
}
