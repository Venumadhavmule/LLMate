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

    @Bean(destroyMethod = "close")
    public GuardedStore sharedStore(LlmateProperties props, ObjectProvider<SharedStoreBackend> custom) {
        LlmateProperties.StoreConfig c = props.getStore();
        String type = c.getType() == null ? "memory" : c.getType().toLowerCase(Locale.ROOT);
        SharedStore backend = switch (type) {
            case "memory" -> new InMemorySharedStore();
            case "redis" -> RedisFactory.create(c.getRedis());
            case "custom" -> {
                SharedStoreBackend b = custom.getIfAvailable();
                if (b == null) {
                    throw new IllegalStateException("llmate.store.type=custom needs a SharedStoreBackend bean");
                }
                yield b.create(c);
            }
            default -> throw new IllegalStateException(
                    "llmate.store.type '" + c.getType() + "' is unknown, supported: memory, redis, custom");
        };
        return new GuardedStore(backend, c.getNamespace(), c.getBreakerFailureThreshold(),
                c.getBreakerRecoveryTimeout(), System::currentTimeMillis);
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
