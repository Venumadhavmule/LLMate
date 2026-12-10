package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.routing.RouterTestSupport.Rig;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** POST /api/v1/audio/transcriptions: OpenAI multipart shape, routed, priced per second of audio. */
class TranscriptionEndpointTest {

    static final class SttAdapter implements LlmProviderAdapter {
        final List<LlmTranscriptionRequest> calls = new ArrayList<>();
        Double duration = 12.0;

        @Override public String providerId() { return "openai"; }
        @Override public Set<LlmCapability> capabilities() { return Set.of(LlmCapability.AUDIO_TRANSCRIPTION); }
        @Override public LlmChatResponse chat(LlmChatRequest r) { throw new UnsupportedOperationException(); }
        @Override public LlmTranscriptionResponse transcribe(LlmTranscriptionRequest r) {
            calls.add(r);
            return LlmTranscriptionResponse.builder().provider("openai").model(r.getModel()).text("hello world")
                    .language("en").duration(duration).build();
        }
    }

    private static MockMvc mvc(SttAdapter a) {
        Rig r = new Rig().build();
        r.registry = new com.llmate.provider.ProviderRegistry(List.of(a));
        r.router = new LlmRouter(r.registry, r.props);
        r.gateway = new com.llmate.gateway.LlmGateway(r.router, r.registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), r.props, new RetryPolicy(r.props), RoutingMetrics.none(),
                r.sleeps::add, () -> 0.0);
        var c = new com.llmate.controller.LlmController(r.gateway, r.registry, r.props, java.util.Optional.empty(), r.router);
        return MockMvcBuilders.standaloneSetup(c).setControllerAdvice(new com.llmate.advice.GlobalExceptionHandler()).build();
    }

    @Test
    void transcribesAndPricesPerSecond() throws Exception {
        SttAdapter a = new SttAdapter();
        mvc(a).perform(multipart("/api/v1/audio/transcriptions")
                        .file(new MockMultipartFile("file", "talk.mp3", "audio/mpeg", new byte[] {1, 2, 3}))
                        .param("model", "whisper-1").param("provider", "openai").param("language", "en"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("hello world"))
                .andExpect(jsonPath("$.duration").value(12.0))
                .andExpect(header().string("x-llmate-served-by", "openai/whisper-1"))
                // catalogue: whisper-1 costs 0.0001 per second
                .andExpect(header().string("x-llmate-response-cost", org.hamcrest.Matchers.startsWith("0.0012")));
        assertThat(a.calls).hasSize(1);
        assertThat(a.calls.get(0).getAudioResource().getFilename()).isEqualTo("talk.mp3");
        assertThat(a.calls.get(0).getLanguage()).isEqualTo("en");
    }

    @Test
    void noDurationMeansNoCostAndAnEmptyFileIsRefused() throws Exception {
        SttAdapter a = new SttAdapter();
        a.duration = null;
        MockMvc m = mvc(a);
        m.perform(multipart("/api/v1/audio/transcriptions")
                        .file(new MockMultipartFile("file", "a.wav", "audio/wav", new byte[] {1}))
                        .param("model", "whisper-1").param("provider", "openai"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("x-llmate-response-cost"));
        m.perform(multipart("/api/v1/audio/transcriptions")
                        .file(new MockMultipartFile("file", "a.wav", "audio/wav", new byte[0])))
                .andExpect(status().isBadRequest());
    }

    @Test
    void tooLargeUploadIs413() {
        var h = new com.llmate.advice.GlobalExceptionHandler();
        assertThat(h.handleTooLarge(new org.springframework.web.multipart.MaxUploadSizeExceededException(1)).getStatusCode().value())
                .isEqualTo(413);
    }

    @Test
    void textFormatIsPlainAndSubtitlesNeedSegments() throws Exception {
        MockMvc m = mvc(new SttAdapter());
        m.perform(multipart("/api/v1/audio/transcriptions")
                        .file(new MockMultipartFile("file", "a.wav", "audio/wav", new byte[] {1}))
                        .param("model", "whisper-1").param("provider", "openai").param("response_format", "text"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.startsWith("text/plain")))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("hello world"));
        m.perform(multipart("/api/v1/audio/transcriptions")
                        .file(new MockMultipartFile("file", "a.wav", "audio/wav", new byte[] {1}))
                        .param("model", "whisper-1").param("provider", "openai").param("response_format", "srt"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void subtitleFormats() {
        var seg = List.of(new com.llmate.model.LlmTranscriptionResponse.Segment(0, 0.0, 1.5, " Hi "),
                new com.llmate.model.LlmTranscriptionResponse.Segment(1, 3661.25, 3662, "Bye"));
        assertThat(com.llmate.controller.LlmController.subtitles(seg, false))
                .isEqualTo("1\n00:00:00,000 --> 00:00:01,500\nHi\n\n2\n01:01:01,250 --> 01:01:02,000\nBye\n\n");
        assertThat(com.llmate.controller.LlmController.subtitles(seg, true)).startsWith("WEBVTT\n\n00:00:00.000 --> 00:00:01.500\nHi");
    }
}
