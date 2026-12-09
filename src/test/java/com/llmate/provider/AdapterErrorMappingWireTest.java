package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.exception.LlmAuthException;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.provider.anthropic.AnthropicProviderAdapter;
import com.llmate.provider.mistral.MistralProviderAdapter;
import com.llmate.provider.ollama.OllamaProviderAdapter;
import com.llmate.provider.openai.OpenAiProviderAdapter;
import com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Parity item 14 d: each adapter type, answered by a local HTTP server with a provider error, must raise the
 * {@link LlmException} whose {@link LlmFailureKind} the retry and fallback rules read. The classification itself is
 * unit-tested in {@code ProviderErrorClassifierTest}; this test checks the wire path (status, headers, body) per adapter.
 */
class AdapterErrorMappingWireTest {

    private static final String OPENAI_CONTEXT_BODY = """
        {"error":{"message":"This model's maximum context length is 8192 tokens.","type":"invalid_request_error",
         "code":"context_length_exceeded"}}""";
    private static final String ANTHROPIC_CONTEXT_BODY = """
        {"type":"error","error":{"type":"invalid_request_error","message":"prompt is too long: 250000 tokens > 200000"}}""";
    private static final String CONTENT_POLICY_BODY = """
        {"error":{"message":"Your request was rejected.","type":"invalid_request_error","code":"content_policy_violation"}}""";
    private static final String PLAIN_BODY = """
        {"error":{"message":"bad field","type":"invalid_request_error"}}""";

    /** One provider error to serve: status, extra headers (name, value pairs) and body. */
    private record Served(int status, String[] headers, String body) {
    }

    /** One expected mapping. */
    private record Case(String name, Served served, LlmFailureKind kind) {
    }

    private static final List<Case> CASES = List.of(
            new Case("429 with Retry-After", new Served(429, new String[]{"Retry-After", "7"}, PLAIN_BODY),
                    LlmFailureKind.RATE_LIMIT),
            new Case("400 context window", new Served(400, new String[0], OPENAI_CONTEXT_BODY),
                    LlmFailureKind.CONTEXT_WINDOW_EXCEEDED),
            new Case("400 prompt too long", new Served(400, new String[0], ANTHROPIC_CONTEXT_BODY),
                    LlmFailureKind.CONTEXT_WINDOW_EXCEEDED),
            new Case("400 content policy", new Served(400, new String[0], CONTENT_POLICY_BODY),
                    LlmFailureKind.CONTENT_POLICY),
            new Case("400 plain", new Served(400, new String[0], PLAIN_BODY), LlmFailureKind.BAD_REQUEST),
            new Case("401", new Served(401, new String[0], PLAIN_BODY), LlmFailureKind.AUTHENTICATION),
            new Case("403", new Served(403, new String[0], PLAIN_BODY), LlmFailureKind.PERMISSION_DENIED),
            new Case("404", new Served(404, new String[0], PLAIN_BODY), LlmFailureKind.NOT_FOUND),
            new Case("500", new Served(500, new String[0], PLAIN_BODY), LlmFailureKind.INTERNAL_SERVER),
            new Case("502", new Served(502, new String[0], PLAIN_BODY), LlmFailureKind.BAD_GATEWAY),
            new Case("503", new Served(503, new String[0], PLAIN_BODY), LlmFailureKind.SERVICE_UNAVAILABLE),
            new Case("529 overloaded", new Served(529, new String[0], PLAIN_BODY), LlmFailureKind.SERVICE_UNAVAILABLE));

    /** Adapter type name and constructor, in the order of the probe in AdapterSocketCloseTest. */
    private static final List<String> TYPES = List.of("openai-compatible", "anthropic", "mistral", "ollama", "openai");

    private static LlmProviderAdapter adapter(String type, Deployment d, Duration timeout) {
        return switch (type) {
            case "openai-compatible" -> new GenericOpenAiCompatibleAdapter(d, timeout);
            case "anthropic" -> new AnthropicProviderAdapter(d, timeout);
            case "mistral" -> new MistralProviderAdapter(d, timeout);
            case "ollama" -> new OllamaProviderAdapter(d, timeout);
            case "openai" -> new OpenAiProviderAdapter(d, timeout);
            default -> throw new IllegalArgumentException(type);
        };
    }

    /** Runs one call against a server that answers {@code served}, and returns what the adapter threw. */
    private static LlmException callAgainst(String type, Served served) throws Exception {
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            for (int i = 0; i + 1 < served.headers().length; i += 2) {
                ex.getResponseHeaders().add(served.headers()[i], served.headers()[i + 1]);
            }
            byte[] out = served.body().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(served.status(), out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            var d = new Deployment("d-1", "g", type, "m", "k",
                    "http://127.0.0.1:" + srv.getAddress().getPort(), 1, 1, 0, 0, 0, null);
            var req = LlmChatRequest.builder().model("m").message(LlmMessage.user("hi")).build();
            try {
                adapter(type, d, Duration.ofSeconds(10)).chat(req);
            } catch (LlmException e) {
                return e;
            } catch (RuntimeException e) {
                throw new AssertionError(type + " did not raise a typed LlmException: " + e, e);
            }
            throw new AssertionError(type + " returned a response for status " + served.status());
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void everyAdapterMapsEveryProviderErrorToItsFailureKind() throws Exception {
        for (String type : TYPES) {
            for (Case c : CASES) {
                LlmException e = callAgainst(type, c.served());
                assertThat(e.failureKind()).as(type + " / " + c.name()).isEqualTo(c.kind());
            }
        }
    }

    /**
     * Retry-After reaches the typed exception through the SDK adapters (OpenAI-compatible, Anthropic, OpenAI).
     * The Spring AI adapters (Mistral, Ollama) get only the status and the body from Spring AI's
     * {@code NonTransientAiException}, so the header is lost there: pinned as a known gap (parity 14 d).
     */
    @Test
    void retryAfterReachesTheTypedExceptionOnlyWhereTheSdkKeepsHeaders() throws Exception {
        for (String type : List.of("openai-compatible", "anthropic", "openai")) {
            LlmException rl = callAgainst(type, new Served(429, new String[]{"Retry-After", "7"}, PLAIN_BODY));
            assertThat(rl).as(type).isInstanceOf(LlmRateLimitException.class);
            assertThat(rl.retryAfter()).as(type).isEqualTo(Duration.ofSeconds(7));
        }
        for (String type : List.of("mistral", "ollama")) {
            LlmException rl = callAgainst(type, new Served(429, new String[]{"Retry-After", "7"}, PLAIN_BODY));
            assertThat(rl).as(type).isInstanceOf(LlmRateLimitException.class);
            assertThat(rl.retryAfter()).as(type + " (known gap: Spring AI drops the headers)").isNull();
        }
    }

    @Test
    void authenticationKeepsItsSubclassOnEveryAdapter() throws Exception {
        for (String type : TYPES) {
            assertThat(callAgainst(type, new Served(401, new String[0], PLAIN_BODY))).as(type)
                    .isInstanceOf(LlmAuthException.class);
        }
    }
}
