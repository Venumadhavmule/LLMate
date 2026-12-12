package com.llmate.routing;

import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.llmate.model.LlmTranscriptionResponse;
import com.openai.models.audio.transcriptions.Transcription;
import org.junit.jupiter.api.Test;

/** LiteLLM {@code cost/transcription}: token pricing (gpt-4o-transcribe) when the usage has tokens, else per second. */
class TokenTranscriptionCostTest {

    private static com.llmate.gateway.LlmGateway gateway() {
        return new Rig().build(new FakeAdapter("openai")).gateway;
    }

    @Test
    void audioTokensAreBilledAtTheAudioPriceTextAndOutputAtTheirOwn() {
        // gpt-4o-transcribe: 6 audio-in, 2.5 text-in, 10 out (USD per million tokens)
        var usage = new LlmTranscriptionResponse.TokenUsage(1_000_000, 1_000_000, 1_000_000);
        var res = LlmTranscriptionResponse.builder().tokenUsage(usage).duration(60.0).build();
        assertThat(gateway().transcriptionCostOfServed("openai/gpt-4o-transcribe", res)).isCloseTo(18.5, within(1e-9));
    }

    @Test
    void noTokenUsageFallsBackToPerSecond() {
        var res = LlmTranscriptionResponse.builder().duration(60.0).build();
        assertThat(gateway().transcriptionCostOfServed("openai/gpt-4o-transcribe", res)).isCloseTo(0.006, within(1e-9));
    }

    @Test
    void aPerSecondModelIgnoresTokens() {
        // whisper-1 declares no token price: the duration prices the call
        var res = LlmTranscriptionResponse.builder().duration(100.0)
                .tokenUsage(new LlmTranscriptionResponse.TokenUsage(5, 5, 5)).build();
        Double c = gateway().transcriptionCostOfServed("openai/whisper-1", res);
        assertThat(c).isNotNull().isCloseTo(0.01, within(1e-9));
    }

    @Test
    void theSdkUsageObjectIsSplitIntoAudioAndText() {
        var tokens = Transcription.Usage.Tokens.builder().inputTokens(30).outputTokens(7).totalTokens(37)
                .inputTokenDetails(Transcription.Usage.Tokens.InputTokenDetails.builder().audioTokens(20).textTokens(10).build())
                .build();
        var u = com.llmate.provider.openai.TranscriptionUsageProbe.of(Transcription.Usage.ofTokens(tokens));
        assertThat(u).isEqualTo(new LlmTranscriptionResponse.TokenUsage(20, 10, 7));
    }
}
