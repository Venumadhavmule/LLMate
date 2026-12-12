package com.llmate.provider.openai;

import com.llmate.model.LlmTranscriptionResponse.TokenUsage;
import com.openai.models.audio.transcriptions.Transcription;

/** Token usage of a transcription, from the OpenAI SDK usage object; null for per-second (duration) usage. */
final class TranscriptionUsage {

    private TranscriptionUsage() {
    }

    static TokenUsage of(Object nativeUsage) {
        if (!(nativeUsage instanceof Transcription.Usage u) || u.tokens().isEmpty()) {
            return null;
        }
        var t = u.tokens().get();
        long audio = 0;
        long text = 0;
        var d = t.inputTokenDetails();
        if (d.isPresent()) {
            audio = d.get().audioTokens().orElse(0L);
            text = d.get().textTokens().orElse(0L);
        }
        if (audio == 0 && text == 0) {
            text = t.inputTokens(); // no split: all input is billed as text, the cheaper reading
        }
        return new TokenUsage(audio, text, t.outputTokens());
    }
}
