package com.llmate.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** Responses {@code input_file} / {@code input_audio} parts become chat parts (LiteLLM {@code _responses_file_part}, {@code _responses_audio_part}). */
class ResponsesInputFileTest {

    @Test
    void inputFileFieldsAreMappedLikeLiteLlm() {
        assertThat(OpenAiResponsesController.filePart(Map.of("type", "input_file", "file_data", "data:application/pdf;base64,AA",
                "filename", "a.pdf"))).isEqualTo(Map.of("file_data", "data:application/pdf;base64,AA", "filename", "a.pdf"));
        assertThat(OpenAiResponsesController.filePart(Map.of("type", "input_file", "file_url", "https://x/a.pdf")))
                .isEqualTo(Map.of("file_id", "https://x/a.pdf"));
        assertThat(OpenAiResponsesController.filePart(Map.of("type", "input_file", "file", Map.of("file_id", "file-1"),
                "mime_type", "application/pdf"))).isEqualTo(Map.of("file_id", "file-1", "format", "application/pdf"));
        assertThatThrownBy(() -> OpenAiResponsesController.filePart(Map.of("type", "input_file", "filename", "a")))
                .hasMessageContaining("file_data");
    }

    @Test
    void inputAudioBecomesAChatInputAudioPart() {
        var audio = Map.of("data", "UklGRg==", "format", "wav");
        assertThat(OpenAiResponsesController.partsOf(java.util.List.of(Map.of("type", "input_text", "text", "hi"),
                Map.of("type", "input_audio", "input_audio", audio)))).isEqualTo(java.util.List.of(
                        Map.of("type", "text", "text", "hi"), Map.of("type", "input_audio", "input_audio", audio)));
        assertThatThrownBy(() -> OpenAiResponsesController.partsOf(java.util.List.of(Map.of("type", "input_audio"))))
                .hasMessageContaining("input_audio.data");
    }
}
