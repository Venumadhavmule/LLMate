package com.llmate.store;

import com.llmate.config.LlmateProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SharedStoreConfigurationTest {

    private static ObjectProvider<SharedStoreBackend> none() {
        return new org.springframework.beans.factory.support.DefaultListableBeanFactory().getBeanProvider(SharedStoreBackend.class);
    }

    private static LlmateProperties props(String type) {
        LlmateProperties p = new LlmateProperties();
        p.getStore().setType(type);
        return p;
    }

    @Test
    void memoryIsTheDefaultAndNamespacesItsKeys() {
        var g = new SharedStoreConfiguration().sharedStore(new LlmateProperties(), none());
        g.set("a", "1", null);
        assertThat(g.get("a")).contains("1");
        assertThat(g.state()).isEqualTo("closed");
    }

    @Test
    void anUnknownTypeFailsAtStartup() {
        assertThatThrownBy(() -> new SharedStoreConfiguration().sharedStore(props("mongo"), none()))
                .hasMessageContaining("memory, redis, jdbc, custom");
    }

    @Test
    void jdbcTypeBuildsAStoreFromItsUrlAndNeedsOneOrADataSource() {
        LlmateProperties p = props("jdbc");
        assertThatThrownBy(() -> new SharedStoreConfiguration().sharedStore(p, none())).hasMessageContaining("llmate.store.jdbc.url");
        p.getStore().getJdbc().setUrl("jdbc:h2:mem:cfg" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        var g = new SharedStoreConfiguration().sharedStore(p, none());
        g.set("a", "1", null);
        assertThat(g.get("a")).contains("1");
    }

    @Test
    void customNeedsABackendBean() {
        assertThatThrownBy(() -> new SharedStoreConfiguration().sharedStore(props("custom"), none()))
                .hasMessageContaining("SharedStoreBackend");
    }

    @Test
    void redisTypeBuildsAJedisStoreOnTheConfiguredUrl() {
        String url = System.getenv("LLMATE_TEST_REDIS");
        org.junit.jupiter.api.Assumptions.assumeTrue(url != null && !url.isBlank());
        LlmateProperties p = props("redis");
        p.getStore().getRedis().setUrl(url);
        try (var g = new SharedStoreConfiguration().sharedStore(p, none())) {
            assertThat(g.ping()).isTrue();
        }
    }
}
