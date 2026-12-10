package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.llmate.model.*;
import com.llmate.openai.OpenAiController;
import com.llmate.openai.OpenAiExceptionHandler;
import com.llmate.provider.LlmProviderAdapter;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Streamed image / speech answers are relayed from wire deployments (as LiteLLM relays them) and refused elsewhere. */
class OpenAiStreamRelayTest {

    static final class Wire implements LlmProviderAdapter {
        final List<LlmPassthroughRequest> calls = new ArrayList<>();
        final String type;
        final String payload;

        Wire(String type, String payload) {
            this.type = type;
            this.payload = payload;
        }

        @Override public String providerId() { return "a"; }
        @Override public Set<LlmCapability> capabilities() { return Set.of(LlmCapability.PASSTHROUGH); }
        @Override public LlmChatResponse chat(LlmChatRequest r) { throw new UnsupportedOperationException(); }
        @Override public LlmPassthroughResponse passthrough(LlmPassthroughRequest r) {
            calls.add(r);
            if (!r.stream()) {
                return new LlmPassthroughResponse(200, type, payload.getBytes(StandardCharsets.UTF_8));
            }
            return new LlmPassthroughResponse(200, type, null,
                    new ByteArrayInputStream(payload.getBytes(StandardCharsets.UTF_8)));
        }
    }

    private static MockMvc mvc(LlmProviderAdapter a) {
        var r = new RouterTestSupport.Rig();
        r.registry = new com.llmate.provider.ProviderRegistry(List.of(a));
        r.router = new LlmRouter(r.registry, r.props);
        r.gateway = new com.llmate.gateway.LlmGateway(r.router, r.registry,
                List.<com.llmate.filter.LlmRequestFilter>of(), new com.llmate.memory.LlmChatMemoryService(),
                r.props, new RetryPolicy(r.props), RoutingMetrics.none(), r.sleeps::add, () -> 0.0);
        return MockMvcBuilders.standaloneSetup(new OpenAiController(r.gateway, r.props))
                .setControllerAdvice(new OpenAiExceptionHandler()).build();
    }

    private static String run(MockMvc m, String path, String json) throws Exception {
        return m.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    @Test
    void imageEventsAreRelayedWithTheDeploymentModel() throws Exception {
        String sse = "event: image_generation.partial_image\ndata: {\"type\":\"image_generation.partial_image\"}\n\n";
        Wire a = new Wire("text/event-stream", sse);
        String out = run(mvc(a), "/v1/images/generations", "{\"model\":\"a/gpt-image-1\",\"prompt\":\"cat\",\"stream\":true}");
        assertThat(out).isEqualTo(sse);
        LlmPassthroughRequest c = a.calls.get(0);
        assertThat(c.stream()).isTrue();
        assertThat(c.path()).isEqualTo("/images/generations");
        assertThat(new String(c.body(), StandardCharsets.UTF_8)).contains("\"model\":\"gpt-image-1\"").contains("\"stream\":true");
    }

    @Test
    void completedImageEventIsRelayedUnchangedWhilePriced() throws Exception {
        String sse = "event: image_generation.completed\ndata: {\"type\":\"image_generation.completed\",\"size\":\"1024x1024\","
                + "\"quality\":\"high\",\"b64_json\":\"AAAA\"}\n\n";
        String out = run(mvc(new Wire("text/event-stream", sse)), "/v1/images/generations",
                "{\"model\":\"a/gpt-image-1\",\"prompt\":\"cat\",\"stream\":true}");
        assertThat(out).isEqualTo(sse);
    }

    @Test
    void speechSseIsRelayed() throws Exception {
        Wire a = new Wire("text/event-stream", "data: {\"type\":\"speech.audio.delta\"}\n\n");
        String out = run(mvc(a), "/v1/audio/speech",
                "{\"model\":\"a/tts-1\",\"input\":\"hi\",\"voice\":\"nova\",\"stream_format\":\"sse\"}");
        assertThat(out).contains("speech.audio.delta");
    }

    @Test
    void transcriptionWithWordTimestampsIsForwardedAsReceived() throws Exception {
        Wire a = new Wire("application/json", "{\"text\":\"hi\",\"words\":[{\"word\":\"hi\",\"start\":0,\"end\":1}]}");
        String out = mvc(a).perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/v1/audio/transcriptions")
                        .file(new org.springframework.mock.web.MockMultipartFile("file", "a.wav", "audio/wav", new byte[] {1, 2}))
                        .part(new org.springframework.mock.web.MockPart("model", "a/whisper-1".getBytes(StandardCharsets.UTF_8)))
                        .part(new org.springframework.mock.web.MockPart("timestamp_granularities[]", "word".getBytes(StandardCharsets.UTF_8)))
                        .param("model", "a/whisper-1").param("timestamp_granularities[]", "word"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(out).contains("\"words\"");
        LlmPassthroughRequest c = a.calls.get(0);
        assertThat(c.path()).isEqualTo("/audio/transcriptions");
        String sent = new String(c.body(), StandardCharsets.ISO_8859_1);
        assertThat(sent).contains("name=\"timestamp_granularities[]\"");
    }

    @Test
    void completionsWithSuffixAreForwardedToTheWireDeployment() throws Exception {
        Wire a = new Wire("application/json", "{\"object\":\"text_completion\",\"choices\":[{\"text\":\"x\"}]}");
        var r = new RouterTestSupport.Rig();
        r.registry = new com.llmate.provider.ProviderRegistry(List.of(a));
        r.router = new LlmRouter(r.registry, r.props);
        r.gateway = new com.llmate.gateway.LlmGateway(r.router, r.registry,
                List.<com.llmate.filter.LlmRequestFilter>of(), new com.llmate.memory.LlmChatMemoryService(),
                r.props, new RetryPolicy(r.props), RoutingMetrics.none(), r.sleeps::add, () -> 0.0);
        MockMvc m = MockMvcBuilders.standaloneSetup(new com.llmate.openai.OpenAiCompletionsController(r.gateway))
                .setControllerAdvice(new OpenAiExceptionHandler()).build();
        var started = m.perform(post("/v1/completions").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/davinci\",\"prompt\":\"p\",\"suffix\":\"s\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
        String out = m.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(started))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(out).contains("text_completion");
        LlmPassthroughRequest c = a.calls.get(0);
        assertThat(c.path()).isEqualTo("/completions");
        assertThat(new String(c.body(), StandardCharsets.UTF_8)).contains("\"suffix\":\"s\"").contains("\"model\":\"davinci\"");
    }
}
