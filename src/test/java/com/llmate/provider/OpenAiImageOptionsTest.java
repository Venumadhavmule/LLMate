package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmImageRequest;
import com.llmate.provider.openai.OpenAiProviderAdapter;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The image options sent to OpenAI carry what the caller asked for and nothing else. */
class OpenAiImageOptionsTest {

    @Test
    void requestedValuesAreForwarded() {
        var req = new LlmImageRequest(null, "a cat", "gpt-image-1", 2, "1536x1024", "high", null,
                Map.of("response_format", "b64_json", "user", "u1"));
        var o = OpenAiProviderAdapter.imageOptions(req, "dall-e-3");
        assertThat(o.getModel()).isEqualTo("gpt-image-1");
        assertThat(o.getN()).isEqualTo(2);
        assertThat(o.getWidth()).isEqualTo(1536);
        assertThat(o.getHeight()).isEqualTo(1024);
        assertThat(o.getQuality()).isEqualTo("high");
        assertThat(o.getStyle()).isNull();
        assertThat(o.getResponseFormat()).isEqualTo("b64_json");
        assertThat(o.getUser()).isEqualTo("u1");
    }

    @Test
    void absentValuesAreNotInvented() {
        var o = OpenAiProviderAdapter.imageOptions(new LlmImageRequest(null, "p", null, null, "auto", null, null, Map.of()), "dall-e-3");
        assertThat(o.getModel()).isEqualTo("dall-e-3");
        assertThat(o.getWidth()).isNull();
        assertThat(o.getQuality()).isNull();
    }
}
