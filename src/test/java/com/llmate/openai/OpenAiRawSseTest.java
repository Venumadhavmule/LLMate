package com.llmate.openai;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmStreamChunk;
import com.llmate.model.LlmUsage;
import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/** Raw frames of a wire deployment are emitted verbatim; the usage-only frame only when the caller asked for it. */
class OpenAiRawSseTest {

    private static List<String> run(boolean includeUsage) {
        LlmStreamChunk text = new LlmStreamChunk();
        text.setWireData("{\"id\":\"s\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"a\"}}],\"x_new\":1}");
        LlmStreamChunk usage = new LlmStreamChunk();
        usage.setUsage(new LlmUsage());
        usage.setWireData("{\"id\":\"s\",\"choices\": [],\"usage\":{\"total_tokens\":4}}");
        return OpenAiController.sse(Flux.just(text, usage), "m", includeUsage)
                .map(e -> e.data()).collectList().block();
    }

    @Test
    void usageFrameIsStrippedWhenNotRequested() {
        assertThat(run(false)).hasSize(2).first().asString().contains("x_new");
        assertThat(run(false).get(1)).isEqualTo("[DONE]");
    }

    @Test
    void usageFrameIsKeptWhenRequested() {
        assertThat(run(true)).hasSize(3);
        assertThat(run(true).get(1)).contains("total_tokens");
    }
}
