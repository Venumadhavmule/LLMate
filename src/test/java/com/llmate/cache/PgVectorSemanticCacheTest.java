package com.llmate.cache;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmate.model.LlmChatResponse;
import com.llmate.store.SharedStoreConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs against a real PostgreSQL with pgvector: set {@code LLMATE_TEST_PG} to the JDBC URL (for example
 * {@code jdbc:postgresql://localhost:5436/llmate_test}); user and password come from {@code LLMATE_TEST_PG_USER} /
 * {@code LLMATE_TEST_PG_PASSWORD} (default {@code llmate}). Skipped otherwise.
 */
@EnabledIfEnvironmentVariable(named = "LLMATE_TEST_PG", matches = ".+")
class PgVectorSemanticCacheTest {

    private final long[] now = {1_000_000};
    private final String table = "sem_test_" + UUID.randomUUID().toString().replace("-", "");
    private DataSource ds;

    private static String env(String k, String d) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? d : v;
    }

    @BeforeEach
    void connect() {
        ds = SharedStoreConfiguration.dataSource(System.getenv("LLMATE_TEST_PG"),
                env("LLMATE_TEST_PG_USER", "llmate"), env("LLMATE_TEST_PG_PASSWORD", "llmate"));
    }

    @AfterEach
    void drop() throws Exception {
        try (var c = ds.getConnection(); var st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + table);
        }
    }

    private PgVectorSemanticCache cache(int max) {
        return new PgVectorSemanticCache(ds, new ObjectMapper().findAndRegisterModules()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false), table, max, () -> now[0]);
    }

    private static LlmChatResponse resp(String id) {
        LlmChatResponse r = new LlmChatResponse();
        r.setId(id);
        return r;
    }

    @Test
    void lookupBeforeAnyStoreIsAMiss() {
        assertThat(cache(10).lookup("s", new float[]{1, 0}, 0.5)).isEmpty();
        assertThat(cache(10).size()).isZero();
    }

    @Test
    void nearestAboveThresholdWins() {
        var c = cache(10);
        c.store("s", new float[]{1, 0}, resp("a"), Duration.ofSeconds(10));
        c.store("s", new float[]{0.9f, 0.3f}, resp("b"), Duration.ofSeconds(10));
        var hit = c.lookup("s", new float[]{1, 0.2f}, 0.9).orElseThrow();
        assertThat(hit.response().getId()).isEqualTo("b");
        assertThat(hit.similarity()).isBetween(0.98, 1.0);
    }

    @Test
    void belowThresholdOtherScopeAndOtherDimensionAreMisses() {
        var c = cache(10);
        c.store("s", new float[]{1, 0}, resp("a"), Duration.ofSeconds(10));
        assertThat(c.lookup("s", new float[]{0, 1}, 0.5)).isEmpty();
        assertThat(c.lookup("other", new float[]{1, 0}, 0.5)).isEmpty();
        assertThat(c.lookup("s", new float[]{1, 0, 0}, 0.5)).isEmpty();
    }

    @Test
    void expiredRowsAreNotServedAndTheOldestIsEvicted() {
        var c = cache(2);
        c.store("s", new float[]{1, 0}, resp("a"), Duration.ofMillis(100));
        now[0] += 100;
        assertThat(c.lookup("s", new float[]{1, 0}, 0.5)).isEmpty();
        assertThat(c.size()).isZero();
        c.store("s", new float[]{1, 0}, resp("x"), Duration.ofSeconds(1));
        c.store("s", new float[]{0, 1}, resp("y"), Duration.ofSeconds(1));
        c.store("s", new float[]{1, 1}, resp("z"), Duration.ofSeconds(1));
        assertThat(c.size()).isEqualTo(2);
        assertThat(c.lookup("s", new float[]{1, 0}, 0.99)).isEmpty();
    }

    @Test
    void anotherInstanceOnTheSameTableSeesTheEntries() {
        cache(10).store("s", new float[]{1, 0}, resp("shared"), Duration.ofSeconds(10));
        assertThat(cache(10).lookup("s", new float[]{1, 0}, 0.99).orElseThrow().response().getId()).isEqualTo("shared");
    }

    @Test
    void aBadTableNameIsRefused() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new PgVectorSemanticCache(ds, new ObjectMapper(), "x; DROP TABLE y", 1, () -> 0));
    }
}
