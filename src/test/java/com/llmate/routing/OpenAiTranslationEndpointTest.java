package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.llmate.model.*;
import com.llmate.openai.OpenAiController;
import com.llmate.openai.OpenAiExceptionHandler;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.routing.RouterTestSupport.Rig;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** POST /v1/audio/translations: routed to the translate op (not transcribe), language is not forwarded. */
class OpenAiTranslationEndpointTest {

    static final class Stt implements LlmProviderAdapter {
        final List<LlmTranscriptionRequest> translated = new ArrayList<>();
        final List<LlmTranscriptionRequest> transcribed = new ArrayList<>();

        @Override public String providerId() { return "a"; }
        @Override public Set<LlmCapability> capabilities() { return Set.of(LlmCapability.AUDIO_TRANSCRIPTION); }
        @Override public LlmChatResponse chat(LlmChatRequest r) { throw new UnsupportedOperationException(); }
        @Override public LlmTranscriptionResponse transcribe(LlmTranscriptionRequest r) {
            transcribed.add(r);
            return LlmTranscriptionResponse.builder().provider("a").model(r.getModel()).text("bonjour").build();
        }
        @Override public LlmTranscriptionResponse translate(LlmTranscriptionRequest r) {
            translated.add(r);
            return LlmTranscriptionResponse.builder().provider("a").model(r.getModel()).text("hello world").build();
        }
    }

    private static MockMvc mvc(Stt a) {
        Rig r = new Rig().build();
        r.registry = new com.llmate.provider.ProviderRegistry(List.of(a));
        r.router = new LlmRouter(r.registry, r.props);
        r.gateway = new com.llmate.gateway.LlmGateway(r.router, r.registry, List.<com.llmate.filter.LlmRequestFilter>of(),
                new com.llmate.memory.LlmChatMemoryService(), r.props, new RetryPolicy(r.props), RoutingMetrics.none(),
                r.sleeps::add, () -> 0.0);
        return MockMvcBuilders.standaloneSetup(new OpenAiController(r.gateway, r.props))
                .setControllerAdvice(new OpenAiExceptionHandler()).build();
    }

    @Test
    void translationsRunTheTranslateOpAndDropLanguage() throws Exception {
        Stt a = new Stt();
        var file = new MockMultipartFile("file", "talk.wav", "audio/wav", new byte[] {1, 2, 3});
        mvc(a).perform(multipart("/v1/audio/translations").file(file)
                        .param("model", "a/whisper-1").param("prompt", "names"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("hello world"));
        assertThat(a.translated).hasSize(1);
        assertThat(a.transcribed).isEmpty();
        assertThat(a.translated.get(0).getAudioResource().getFilename()).isEqualTo("talk.wav");
        assertThat(a.translated.get(0).getLanguage()).isNull();
        assertThat(a.translated.get(0).getPrompt()).isEqualTo("names");
        mvc(a).perform(multipart("/v1/audio/translations").file(file)
                        .param("model", "a/whisper-1").param("response_format", "verbose_json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.task").value("translate"));
    }

    @Test
    void missingFileIsAnOpenAiBadRequest() throws Exception {
        mvc(new Stt()).perform(multipart("/v1/audio/translations").param("model", "a/whisper-1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.param").value("file"));
    }
}
