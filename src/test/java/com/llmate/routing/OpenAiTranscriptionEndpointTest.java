package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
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

/** POST /v1/audio/transcriptions: OpenAI multipart in, OpenAI response formats out. */
class OpenAiTranscriptionEndpointTest {

    static final class Stt implements LlmProviderAdapter {
        final List<LlmTranscriptionRequest> calls = new ArrayList<>();
        List<LlmTranscriptionResponse.Segment> segments = null;

        @Override public String providerId() { return "a"; }
        @Override public Set<LlmCapability> capabilities() { return Set.of(LlmCapability.AUDIO_TRANSCRIPTION); }
        @Override public LlmChatResponse chat(LlmChatRequest r) { throw new UnsupportedOperationException(); }
        @Override public LlmTranscriptionResponse transcribe(LlmTranscriptionRequest r) {
            calls.add(r);
            return LlmTranscriptionResponse.builder().provider("a").model(r.getModel()).text("hello world")
                    .language("en").duration(2.5).segments(segments).build();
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

    private static MockMultipartFile wav() {
        return new MockMultipartFile("file", "talk.wav", "audio/wav", new byte[] {1, 2, 3});
    }

    @Test
    void jsonIsTheDefaultAndOptionsReachTheProvider() throws Exception {
        Stt a = new Stt();
        mvc(a).perform(multipart("/v1/audio/transcriptions").file(wav())
                        .param("model", "a/whisper-1").param("language", "en").param("prompt", "names"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.startsWith("application/json")))
                .andExpect(jsonPath("$.text").value("hello world"));
        assertThat(a.calls).hasSize(1);
        assertThat(a.calls.get(0).getAudioResource().getFilename()).isEqualTo("talk.wav");
        assertThat(a.calls.get(0).getLanguage()).isEqualTo("en");
        assertThat(a.calls.get(0).getPrompt()).isEqualTo("names");
    }

    @Test
    void textFormatIsPlainText() throws Exception {
        mvc(new Stt()).perform(multipart("/v1/audio/transcriptions").file(wav())
                        .param("model", "a/whisper-1").param("response_format", "text"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.startsWith("text/plain")))
                .andExpect(content().string("hello world"));
    }

    @Test
    void verboseJsonAddsLanguageDurationAndTask() throws Exception {
        mvc(new Stt()).perform(multipart("/v1/audio/transcriptions").file(wav())
                        .param("model", "a/whisper-1").param("response_format", "verbose_json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.task").value("transcribe"))
                .andExpect(jsonPath("$.language").value("en"))
                .andExpect(jsonPath("$.duration").value(2.5));
    }

    @Test
    void subtitlesNeedSegmentsAndOtherErrorsAreOpenAiShaped() throws Exception {
        Stt a = new Stt();
        MockMvc m = mvc(a);
        m.perform(multipart("/v1/audio/transcriptions").file(wav())
                        .param("model", "a/whisper-1").param("response_format", "srt"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.param").value("response_format"));
        m.perform(multipart("/v1/audio/transcriptions").file(wav()).param("response_format", "json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.param").value("model"));
        m.perform(multipart("/v1/audio/transcriptions").file(wav())
                        .param("model", "a/whisper-1").param("response_format", "bogus"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.param").value("response_format"));
        m.perform(multipart("/v1/audio/transcriptions").file(new MockMultipartFile("file", "a.wav", "audio/wav", new byte[0]))
                        .param("model", "a/whisper-1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.param").value("file"));
        assertThat(a.calls).hasSize(1); // only the srt call reached the provider: the empty file and the rest were refused first
    }

    @Test
    void srtWithSegmentsIsSubRip() throws Exception {
        Stt a = new Stt();
        a.segments = List.of(new LlmTranscriptionResponse.Segment(0, 0.0, 1.5, "Hi"));
        mvc(a).perform(multipart("/v1/audio/transcriptions").file(wav())
                        .param("model", "a/whisper-1").param("response_format", "srt"))
                .andExpect(status().isOk())
                .andExpect(content().string("1\n00:00:00,000 --> 00:00:01,500\nHi\n\n"));
    }
}
