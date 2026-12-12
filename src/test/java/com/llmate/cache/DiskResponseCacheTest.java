package com.llmate.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DiskResponseCacheTest {

    @TempDir Path dir;
    long[] now = {1_000};

    private DiskResponseCache<List> cache(int max) {
        return new DiskResponseCache<>(dir.resolve("c"), new ObjectMapper(), List.class, max, 1000, () -> now[0]);
    }

    @Test
    void roundTripSurvivesANewInstance() {
        cache(10).put("k", List.of("a", "b"), Duration.ofSeconds(10));
        assertThat(cache(10).get("k", null)).contains(List.of("a", "b"));
        assertThat(cache(10).get("other", null)).isEmpty();
    }

    @Test
    void expiredEntryIsAMissAndIsRemoved() {
        DiskResponseCache<List> c = cache(10);
        c.put("k", List.of("a"), Duration.ofMillis(100));
        now[0] += 100;
        assertThat(c.get("k", null)).isEmpty();
        assertThat(c.size()).isZero();
    }

    @Test
    void maxAgeIsHonoured() {
        DiskResponseCache<List> c = cache(10);
        c.put("k", List.of("a"), Duration.ofSeconds(10));
        now[0] += 500;
        assertThat(c.get("k", Duration.ofMillis(100))).isEmpty();
        assertThat(c.get("k", Duration.ofMillis(1000))).isPresent();
    }

    @Test
    void sizeCapDropsExpiredThenOldest() throws Exception {
        DiskResponseCache<List> c = cache(2);
        c.put("old", List.of("1"), Duration.ofSeconds(100));
        Files.walk(dir.resolve("c")).filter(Files::isRegularFile)
                .forEach(p -> p.toFile().setLastModified(1_000));
        c.put("mid", List.of("2"), Duration.ofSeconds(100));
        c.put("new", List.of("3"), Duration.ofSeconds(100));
        assertThat(c.size()).isEqualTo(2);
        assertThat(c.get("old", null)).isEmpty();
        assertThat(c.get("new", null)).isPresent();
    }

    @Test
    void corruptFileIsAMiss() throws Exception {
        DiskResponseCache<List> c = cache(10);
        c.put("k", List.of("a"), Duration.ofSeconds(10));
        try (var s = Files.list(dir.resolve("c"))) {
            Files.writeString(s.findFirst().orElseThrow(), "{not json");
        }
        assertThat(c.get("k", null)).isEmpty();
    }
}
