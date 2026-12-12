package com.llmate.routing;

import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.model.LlmChatRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Context-window pre-filter and the provider's x-should-retry hint. */
class PreCallAndHintsTest {

    private static LlmChatRequest big(String provider, String model, int chars) {
        return LlmChatRequest.builder().provider(provider).model(model).userMessage("lorem ipsum dolor sit amet ".repeat(chars / 26 + 1).substring(0, chars)).build();
    }

    @Test
    void oversizedPromptIsNotSentAndFallsOverToTheContextWindowChain() {
        FakeAdapter small = new FakeAdapter("openai").thenOk("never");
        FakeAdapter large = new FakeAdapter("anthropic").thenOk("fits");
        Rig rig = new Rig().configure(p -> {
            p.getRouting().getMaxInputTokens().put("gpt-4o", 100);
            p.getRouting().getContextWindowFallbacks().put("gpt-4o", List.of("anthropic/claude-x"));
        }).build(small, large);

        // 100 tokens window, tolerance 2 => 200 tokens at most; 2000 chars of English are about 400 BPE tokens
        var r = rig.gateway.chat(big("openai", "gpt-4o", 2000));
        assertThat(small.calls).isEmpty();
        assertThat(r.getServedBy()).isEqualTo("anthropic/claude-x");
    }

    @Test
    void promptWithinTheWindowIsStillSent() {
        // 700 chars are about 140 exact BPE tokens (o200k): inside a 200 window, so sent
        FakeAdapter a = new FakeAdapter("openai").thenOk("ok");
        Rig rig = new Rig().configure(p -> p.getRouting().getMaxInputTokens().put("gpt-4o", 200)).build(a);
        rig.gateway.chat(big("openai", "gpt-4o", 700));
        assertThat(a.calls).hasSize(1);
    }

    @Test
    void oversizedPromptWithoutChainRaisesContextWindowError() {
        FakeAdapter a = new FakeAdapter("openai").thenOk("never");
        Rig rig = new Rig().configure(p -> p.getRouting().getMaxInputTokens().put("openai/gpt-4o", 10)).build(a);
        assertThatThrownBy(() -> rig.gateway.chat(big("openai", "gpt-4o", 1000)))
                .isInstanceOf(LlmException.class)
                .satisfies(e -> assertThat(((LlmException) e).failureKind())
                        .isEqualTo(LlmFailureKind.CONTEXT_WINDOW_EXCEEDED));
        assertThat(a.calls).isEmpty();
    }

    @Test
    void shouldRetryFalseHintStopsRetriesOnA5xx() {
        LlmException e = new LlmProviderException("openai", "boom", 503, LlmFailureKind.SERVICE_UNAVAILABLE, null, null)
                .withShouldRetryHint(false);
        FakeAdapter a = new FakeAdapter("openai").thenFail(e);
        Rig rig = new Rig().configure(p -> p.getRouting().getRetry().setNumRetries(3)).build(a);
        assertThatThrownBy(() -> rig.gateway.chat(request("openai", "gpt-4o"))).isInstanceOf(LlmException.class);
        assertThat(a.calls).hasSize(1);
    }

    @Test
    void shouldRetryTrueHintRetriesA400() {
        LlmException e = new LlmProviderException("openai", "odd", 400, LlmFailureKind.BAD_REQUEST, null, null)
                .withShouldRetryHint(true);
        FakeAdapter a = new FakeAdapter("openai").thenFail(e).thenOk("ok");
        Rig rig = new Rig().configure(p -> p.getRouting().getRetry().setNumRetries(2)).build(a);
        rig.gateway.chat(request("openai", "gpt-4o"));
        assertThat(a.calls).hasSize(2);
    }
}
