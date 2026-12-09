package com.llmate.provider.openai;

import com.llmate.model.LlmTranscriptionResponse;

/** Test access to the package-private {@code TranscriptionUsage}. */
public final class TranscriptionUsageProbe {
    private TranscriptionUsageProbe() { }

    public static LlmTranscriptionResponse.TokenUsage of(Object nativeUsage) {
        return TranscriptionUsage.of(nativeUsage);
    }
}
