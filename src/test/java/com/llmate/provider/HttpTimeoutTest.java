package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The deployment timeout is also the hard timeout of the HTTP client: a silent server is given up on. */
class HttpTimeoutTest {

    @Test
    void deploymentTimeoutIsTheHardHttpTimeout() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            try {
                release.await(10, TimeUnit.SECONDS); // never answers in time
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            ex.close();
        });
        srv.start();
        try {
            var d = new Deployment("d-1", "g", "openai-compatible", "m", "k",
                    "http://127.0.0.1:" + srv.getAddress().getPort(), 1, 1, 0, 0, 0, null);
            var adapter = new GenericOpenAiCompatibleAdapter(d, Duration.ofMillis(300));
            long t0 = System.nanoTime();
            Throwable thrown = null;
            try {
                adapter.chat(LlmChatRequest.builder().model("m").message(LlmMessage.user("hi")).build());
            } catch (RuntimeException e) {
                thrown = e;
            }
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertThat(thrown).isNotNull();
            assertThat(ms).isLessThan(5_000);
        } finally {
            release.countDown();
            srv.stop(0);
        }
    }

    private interface Make { LlmProviderAdapter make(Deployment d, Duration t); }

    private void silentServerIsCut(String type, Make make) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            ex.close();
        });
        srv.start();
        try {
            var d = new Deployment("d-1", "g", type, "m", "k",
                    "http://127.0.0.1:" + srv.getAddress().getPort(), 1, 1, 0, 0, 0, null);
            var adapter = make.make(d, Duration.ofMillis(300));
            long t0 = System.nanoTime();
            Throwable thrown = null;
            try {
                adapter.chat(LlmChatRequest.builder().model("m").message(LlmMessage.user("hi")).build());
            } catch (RuntimeException e) {
                thrown = e;
            }
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertThat(thrown).isNotNull();
            assertThat(ms).isLessThan(5_000);
        } finally {
            release.countDown();
            srv.stop(0);
        }
    }

    @Test
    void anthropicDeploymentTimeoutIsTheHardHttpTimeout() throws Exception {
        silentServerIsCut("anthropic", com.llmate.provider.anthropic.AnthropicProviderAdapter::new);
    }

    @Test
    void mistralDeploymentTimeoutIsTheHardHttpTimeout() throws Exception {
        silentServerIsCut("mistral", com.llmate.provider.mistral.MistralProviderAdapter::new);
    }

    @Test
    void ollamaDeploymentTimeoutIsTheHardHttpTimeout() throws Exception {
        silentServerIsCut("ollama", com.llmate.provider.ollama.OllamaProviderAdapter::new);
    }
}
