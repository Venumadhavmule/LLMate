package com.llmate.routing;

import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.model.LlmChatRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Table port of LiteLLM {@code router-core/tests/retry_loop.rs} (blocking loop): the same failure sequences, retry
 * budgets and the sleeps between attempts. Jitter draws 0, so each sleep is exactly the backoff or Retry-After.
 * Where Java and LiteLLM differ the expectation is the Java behaviour and the case says so.
 */
class RetryLoopParityTest {

    static LlmException server() {
        return new LlmProviderException("openai", "boom", 500, LlmFailureKind.INTERNAL_SERVER, null, null);
    }

    static LlmException rateLimit(Duration retryAfter) {
        return new LlmRateLimitException("slow", retryAfter, null);
    }

    static Stream<Arguments> cases() {
        Consumer<com.llmate.config.LlmateProperties> none = p -> { };
        return Stream.of(
                // a lone deployment's retry waits at least the configured retry-after floor
                Arguments.of("retry-after floor applies to a lone deployment", none,
                        List.of(server()), 1, true, 2, List.of(Duration.ofSeconds(3)),
                        (Consumer<com.llmate.config.LlmateProperties>) p -> p.getRouting().getRetry()
                                .setRetryAfter(Duration.ofSeconds(3))),
                // exponential backoff from 0.5 s, capped at max-delay (8 s)
                Arguments.of("backoff doubles from 0.5 s and caps at 8 s", none,
                        List.of(server(), server(), server(), server(), server(), server()), 6, true, 7,
                        List.of(Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(2),
                                Duration.ofSeconds(4), Duration.ofSeconds(8), Duration.ofSeconds(8)), none),
                // a provider Retry-After is used as the wait, capped at max-retry-after (60 s)
                Arguments.of("Retry-After is capped at one minute", none,
                        List.of(rateLimit(Duration.ofHours(1))), 1, true, 2, List.of(Duration.ofSeconds(60)), none),
                // DIFFERENCE from LiteLLM: its retry_loop.rs sleeps once more (1 s) after the last failed retry, before
                // the error surfaces. No attempt follows that wait, so LLMate does not sleep: one wait only.
                Arguments.of("no wait after the last failed retry (LiteLLM: a wasted 1 s, deliberately not copied)", none,
                        List.of(server(), server()), 1, false, 2, List.of(Duration.ofMillis(500)), none),
                // a per-error budget of 0 refuses the retry: one call, no wait
                Arguments.of("a zero budget for rate limits refuses the retry", none,
                        List.of(rateLimit(null)), 2, false, 1, List.<Duration>of(),
                        (Consumer<com.llmate.config.LlmateProperties>) p -> p.getRouting().getRetry()
                                .getPerError().put("rate-limit", 0))
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void theBlockingLoopCallsAndSleepsAsLiteLlm(String name, Consumer<com.llmate.config.LlmateProperties> ignored,
            List<LlmException> failures, int numRetries, boolean succeeds, int calls, List<Duration> sleeps,
            Consumer<com.llmate.config.LlmateProperties> configure) {
        FakeAdapter openai = new FakeAdapter("openai");
        for (LlmException f : failures) {
            openai.thenFail(f);
        }
        if (succeeds) {
            openai.thenOk("done");
        }
        RouterTestSupport.Rig r = new RouterTestSupport.Rig().configure(p -> {
            p.getRouting().setDefaultProvider("openai");
            p.getRouting().setDefaultModel("m");
            p.getRouting().getRetry().setNumRetries(numRetries);
            configure.accept(p);
        }).build(openai);
        LlmChatRequest req = request("openai", "gpt-4o");
        if (succeeds) {
            assertThat(r.gateway.chat(req).firstContent()).isEqualTo("done");
        } else {
            assertThatThrownBy(() -> r.gateway.chat(req)).isInstanceOf(LlmException.class);
        }
        assertThat(openai.calls).as("calls").hasSize(calls);
        assertThat(r.sleeps).as("sleeps").containsExactlyElementsOf(sleeps);
    }
}
