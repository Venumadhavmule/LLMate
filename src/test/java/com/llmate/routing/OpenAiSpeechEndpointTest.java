package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.llmate.model.*;
import com.llmate.openai.OpenAiController;
import com.llmate.openai.OpenAiExceptionHandler;
import com.llmate.provider.LlmProviderAdapter;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** POST /v1/audio/speech: OpenAI body in, raw audio bytes out. */
class OpenAiSpeechEndpointTest {

    static final class Tts implements LlmProviderAdapter {
        LlmTtsRequest last;

        @Override public String providerId() { return "a"; }
        @Override public Set<LlmCapability> capabilities() { return Set.of(LlmCapability.AUDIO_TTS); }
        @Override public LlmTtsResponse textToSpeech(LlmTtsRequest r) {
            last = r;
            return new LlmTtsResponse("a", r.getModel(), new byte[] {1, 2, 3}, r.getResponseFormat());
        }
        @Override public LlmChatResponse chat(LlmChatRequest request) { throw new UnsupportedOperationException(); }
    }

    @Test
    void speechReturnsAudioBytesAndForwardsOptions() throws Exception {
        Tts a = new Tts();
        var r = new RouterTestSupport.Rig();
        r.registry = new com.llmate.provider.ProviderRegistry(List.of(a));
        r.router = new LlmRouter(r.registry, r.props);
        r.gateway = new com.llmate.gateway.LlmGateway(r.router, r.registry,
                List.<com.llmate.filter.LlmRequestFilter>of(), new com.llmate.memory.LlmChatMemoryService(),
                r.props, new RetryPolicy(r.props), RoutingMetrics.none(), r.sleeps::add, () -> 0.0);
        MockMvc m = MockMvcBuilders.standaloneSetup(new OpenAiController(r.gateway, r.props))
                .setControllerAdvice(new OpenAiExceptionHandler()).build();

        m.perform(post("/v1/audio/speech").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/tts-1\",\"input\":\"hello\",\"voice\":{\"id\":\"nova\"},\"response_format\":\"wav\",\"speed\":1.5,\"instructions\":\"speak slowly\"}"))
                .andExpect(status().isOk()).andExpect(content().contentType("audio/wav"))
                .andExpect(content().bytes(new byte[] {1, 2, 3}));
        assertThat(a.last.getVoice()).isEqualTo("nova");
        assertThat(a.last.getSpeed()).isEqualTo(1.5f);
        assertThat(a.last.getResponseFormat()).isEqualTo("wav");
        assertThat(a.last.getInstructions()).isEqualTo("speak slowly");

        m.perform(post("/v1/audio/speech").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/tts-1\",\"input\":\"x\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.param").value("voice"));

        m.perform(post("/v1/audio/speech").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/tts-1\",\"input\":\"x\",\"voice\":\"nova\",\"stream_format\":\"sse\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.param").value("stream_format"));
        m.perform(post("/v1/images/generations").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/img\",\"prompt\":\"cat\",\"stream\":true}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.param").value("stream"));
        m.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/v1/audio/transcriptions")
                .file(new org.springframework.mock.web.MockMultipartFile("file", "a.wav", "audio/wav", new byte[] {1}))
                .param("model", "a/whisper").param("stream", "true"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.param").value("stream"))
                .andExpect(jsonPath("$.error.code").value("unsupported_parameter"));
        m.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/v1/audio/transcriptions")
                .file(new org.springframework.mock.web.MockMultipartFile("file", "a.wav", "audio/wav", new byte[] {1}))
                .param("model", "a/whisper").param("timestamp_granularities[]", "word"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.param").value("timestamp_granularities"))
                .andExpect(jsonPath("$.error.code").value("unsupported_parameter"));
    }
}
