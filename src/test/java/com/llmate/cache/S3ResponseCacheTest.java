package com.llmate.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/** Fake S3 (path-style PUT / GET on an HttpServer). */
class S3ResponseCacheTest {

    private HttpServer server;
    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    private final Map<String, String> lastHeaders = new ConcurrentHashMap<>();
    private final long[] now = {1_700_000_000_000L};

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            ex.getRequestHeaders().forEach((k, v) -> lastHeaders.put(k.toLowerCase(), v.get(0)));
            if ("PUT".equals(ex.getRequestMethod())) {
                objects.put(path, ex.getRequestBody().readAllBytes());
                ex.sendResponseHeaders(200, -1);
            } else if (objects.containsKey(path)) {
                byte[] b = objects.get(path);
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
            } else {
                ex.sendResponseHeaders(404, -1);
            }
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private S3ResponseCache<List> cache(int maxBytes) {
        return new S3ResponseCache<>("http://127.0.0.1:" + server.getAddress().getPort(), "bkt", "llmate/chat/", "eu-west-1",
                "AKIDEXAMPLE", "secret", new ObjectMapper(), List.class, maxBytes, () -> now[0]);
    }

    @Test
    void roundTripIsSignedAndStoredUnderThePrefix() {
        S3ResponseCache<List> c = cache(10_000);
        c.put("k", List.of("a", "b"), Duration.ofSeconds(60));
        assertThat(objects.keySet()).singleElement().asString().startsWith("/bkt/llmate/chat/").endsWith(".json");
        assertThat(lastHeaders.get("authorization")).startsWith("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/")
                .contains("/eu-west-1/s3/aws4_request").contains("SignedHeaders=cache-control;expires;host;x-amz-content-sha256;x-amz-date");
        assertThat(lastHeaders.get("cache-control")).isEqualTo("max-age=60");
        assertThat(lastHeaders).containsKey("expires");
        assertThat(c.get("k", null)).contains(List.of("a", "b"));
        assertThat(c.get("other", null)).isEmpty();
    }

    @Test
    void expiredObjectsAndTooOldEntriesAreMisses() {
        S3ResponseCache<List> c = cache(10_000);
        c.put("k", List.of("a"), Duration.ofSeconds(60));
        now[0] += 30_000;
        assertThat(c.get("k", Duration.ofSeconds(10))).isEmpty();
        assertThat(c.get("k", Duration.ofSeconds(100))).contains(List.of("a"));
        now[0] += 31_000;
        assertThat(c.get("k", null)).isEmpty();
    }

    @Test
    void oversizedEntriesAreNotWrittenAndAnUnreachableBucketIsAMiss() {
        cache(10).put("k", List.of("a", "b", "c"), Duration.ofSeconds(60));
        assertThat(objects).isEmpty();
        S3ResponseCache<List> down = new S3ResponseCache<>("http://127.0.0.1:1", "b", "", "r", "a", "s", new ObjectMapper(), List.class, 100, () -> now[0]);
        down.put("k", List.of("a"), Duration.ofSeconds(1));
        assertThat(down.get("k", null)).isEmpty();
    }
}
