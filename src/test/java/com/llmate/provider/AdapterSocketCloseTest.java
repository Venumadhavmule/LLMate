package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.routing.Deployment;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Parity item 5.3 a: does a timed-out adapter call close its socket? A raw server accepts the connection, reads
 * whatever the client sends, then waits: the moment the client closes the socket, the server reads end-of-stream.
 * The measured delay after the client's call returns tells whether the request really stopped on the wire.
 */
class AdapterSocketCloseTest {

    private static final Duration TIMEOUT = Duration.ofMillis(200);
    /** Upper bound of the delay between the call giving up and the socket closing (LiteLLM closes at once). */
    private static final long CLOSE_WITHIN_MS = 1_000;

    private interface Make { LlmProviderAdapter make(Deployment d, Duration t); }

    /** Result of one probe: the call's duration, and the delay between the call's end and the server's EOF (-1: never). */
    record Probe(String type, long callMs, long eofAfterReturnMs) {
        boolean closedInTime() {
            return eofAfterReturnMs >= 0 && eofAfterReturnMs <= CLOSE_WITHIN_MS;
        }
    }

    private static Probe probe(String type, Make make) throws Exception {
        return probe(type, make, TIMEOUT, false);
    }

    /**
     * {@code interruptOnly}: the HTTP client has a long timeout (10 s) and the caller gives up after TIMEOUT by
     * interrupting the call thread, as LlmGateway.withTimeout does for the request timeout.
     */
    private static Probe probe(String type, Make make, Duration callerTimeout, boolean interruptOnly) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(15_000);
            AtomicLong eofAt = new AtomicLong(-1);
            CompletableFuture<Void> serving = CompletableFuture.runAsync(() -> {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(15_000);
                    InputStream in = s.getInputStream();
                    byte[] buf = new byte[8192];
                    // read what the client sends, then wait for its close
                    while (in.read(buf) != -1) {
                        // drain
                    }
                    eofAt.set(System.nanoTime());
                } catch (java.io.IOException ignored) {
                    // server timeout or reset: eofAt stays -1
                }
            });
            var d = new Deployment("d-1", "g", type, "m", "k",
                    "http://127.0.0.1:" + server.getLocalPort(), 1, 1, 0, 0, 0, null);
            var adapter = make.make(d, interruptOnly ? Duration.ofSeconds(10) : callerTimeout);
            long t0 = System.nanoTime();
            long returned;
            if (interruptOnly) {
                Thread caller = Thread.ofVirtual().start(() -> {
                    try {
                        adapter.chat(LlmChatRequest.builder().model("m").message(LlmMessage.user("hi")).build());
                    } catch (RuntimeException expected) {
                        // interrupted
                    }
                });
                caller.join(callerTimeout.toMillis());
                caller.interrupt();
                caller.join(10_000);
                returned = System.nanoTime();
            } else {
                try {
                    adapter.chat(LlmChatRequest.builder().model("m").message(LlmMessage.user("hi")).build());
                } catch (RuntimeException expected) {
                    // the timeout is expected
                }
                returned = System.nanoTime();
            }
            long callMs = (returned - t0) / 1_000_000;
            // wait for the server to observe the close (or give up)
            try {
                serving.get(10, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // no EOF observed
            }
            long eof = eofAt.get();
            long after = eof < 0 ? -1 : Math.max(0, (eof - returned) / 1_000_000);
            return new Probe(type, callMs, after);
        }
    }

    /** Regression guard for the measurement of parity item 5.3 a (all five adapters close the socket). */
    @Test
    void adaptersCloseTheSocketWhenTheyGiveUp() throws Exception {
        List<Probe> probes = new ArrayList<>();
        // warm-up: the first call loads the client classes and would inflate its own timing
        probe("openai-compatible", (d, t) -> new com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter(d, t));
        probes.add(probe("openai-compatible", (d, t) -> new com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter(d, t)));
        probes.add(probe("anthropic", com.llmate.provider.anthropic.AnthropicProviderAdapter::new));
        probes.add(probe("mistral", com.llmate.provider.mistral.MistralProviderAdapter::new));
        probes.add(probe("ollama", com.llmate.provider.ollama.OllamaProviderAdapter::new));
        probes.add(probe("openai", com.llmate.provider.openai.OpenAiProviderAdapter::new));

        probes.add(probe("openai-compatible", (d, t) -> new com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter(d, t), TIMEOUT, true));
        probes.add(probe("anthropic", com.llmate.provider.anthropic.AnthropicProviderAdapter::new, TIMEOUT, true));
        probes.add(probe("mistral", com.llmate.provider.mistral.MistralProviderAdapter::new, TIMEOUT, true));
        probes.add(probe("ollama", com.llmate.provider.ollama.OllamaProviderAdapter::new, TIMEOUT, true));
        probes.add(probe("openai", com.llmate.provider.openai.OpenAiProviderAdapter::new, TIMEOUT, true));

        System.out.println("=== socket close after timeout (timeout " + TIMEOUT.toMillis() + " ms) ===");
        for (Probe p : probes) {
            System.out.println(p.type() + ": call " + p.callMs() + " ms, server EOF after return "
                    + (p.eofAfterReturnMs() < 0 ? "never" : p.eofAfterReturnMs() + " ms")
                    + (p.closedInTime() ? "  [closed]" : "  [LEAKS]"));
        }
        // no adapter may keep the request on the wire after it gave up, on either timeout path
        assertThat(probes).allSatisfy(p -> assertThat(p.closedInTime()).as(p.type() + " closed").isTrue());
    }
}
