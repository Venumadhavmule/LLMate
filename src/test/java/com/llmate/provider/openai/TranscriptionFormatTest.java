package com.llmate.provider.openai;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** whisper is asked for verbose_json (it carries the duration the per-second cost needs); other formats are kept. */
class TranscriptionFormatTest {

    @Test
    void whisperDefaultsToVerbose() {
        assertThat(OpenAiProviderAdapter.wantsVerbose("whisper-1", null)).isTrue();
        assertThat(OpenAiProviderAdapter.wantsVerbose("whisper-1", "json")).isTrue();
        assertThat(OpenAiProviderAdapter.wantsVerbose("whisper-1", "srt")).isFalse();
        assertThat(OpenAiProviderAdapter.wantsVerbose("gpt-4o-transcribe", "json")).isFalse();
    }
}
