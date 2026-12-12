package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Per-deployment health probe: GET {base-url}/models with the deployment key. */
class ModelsProbeTest {

    @Test
    void probeFollowsTheStatusOfModelsAndSendsTheKey() throws Exception {
        AtomicInteger status = new AtomicInteger(200);
        AtomicReference<String> auth = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/v1/models", ex -> {
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            ex.sendResponseHeaders(status.get(), -1);
            ex.close();
        });
        srv.start();
        try {
            String base = "http://127.0.0.1:" + srv.getAddress().getPort() + "/v1";
            var d = new Deployment("d-1", "g", "openai-compatible", "m", "sk-1", base, 1, 1, 0, 0, 0, null);
            var adapter = new GenericOpenAiCompatibleAdapter(d);
            assertThat(adapter.isAvailable()).isTrue();
            assertThat(auth.get()).isEqualTo("Bearer sk-1");
            status.set(404); // no /models endpoint: still up
            assertThat(adapter.isAvailable()).isTrue();
            status.set(503);
            assertThat(adapter.isAvailable()).isFalse();
            status.set(401);
            assertThat(adapter.isAvailable()).isFalse();
        } finally {
            srv.stop(0);
        }
        assertThat(ModelsProbe.isUp("http://127.0.0.1:1/v1", null, Duration.ofSeconds(1))).isFalse(); // refused
    }

    @Test
    void anthropicProbeUsesV1ModelsWithKeyAndVersionHeaders() throws Exception {
        AtomicReference<String> key = new AtomicReference<>();
        AtomicReference<String> ver = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/v1/models", ex -> {
            key.set(ex.getRequestHeaders().getFirst("x-api-key"));
            ver.set(ex.getRequestHeaders().getFirst("anthropic-version"));
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        srv.start();
        try {
            String base = "http://127.0.0.1:" + srv.getAddress().getPort();
            assertThat(ModelsProbe.isUpAnthropic(base, "sk-a", Duration.ofSeconds(2))).isTrue();
            assertThat(key.get()).isEqualTo("sk-a");
            assertThat(ver.get()).isEqualTo("2023-06-01");
            var d = new Deployment("m-1", "g", "mistral", "m", "sk-m", base, 1, 1, 0, 0, 0, null);
            assertThat(new com.llmate.provider.mistral.MistralProviderAdapter(d).isAvailable()).isTrue(); // 404 on /models: server is up
            var a = new Deployment("a-1", "g", "anthropic", "m", "sk-a2", base, 1, 1, 0, 0, 0, null);
            assertThat(new com.llmate.provider.anthropic.AnthropicProviderAdapter(a).isAvailable()).isTrue();
            assertThat(key.get()).isEqualTo("sk-a2");
        } finally {
            srv.stop(0);
        }
    }
}
