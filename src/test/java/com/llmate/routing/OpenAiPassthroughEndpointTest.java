package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.llmate.model.*;
import com.llmate.openai.OpenAiExceptionHandler;
import com.llmate.openai.OpenAiPassthroughController;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.routing.RouterTestSupport.Rig;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockPart;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Catch-all /v1/**: unmapped OpenAI endpoints are forwarded as is to a PASSTHROUGH deployment (plan slice E). */
class OpenAiPassthroughEndpointTest {

    static final class Wire implements LlmProviderAdapter {
        final List<LlmPassthroughRequest> calls = new ArrayList<>();
        final Set<LlmCapability> caps;
        String answer = "{\"id\":\"file-1\",\"object\":\"file\"}";

        Wire(Set<LlmCapability> caps) {
            this.caps = caps;
        }

        @Override public String providerId() { return "a"; }
        @Override public Set<LlmCapability> capabilities() { return caps; }
        @Override public LlmChatResponse chat(LlmChatRequest r) { throw new UnsupportedOperationException(); }
        @Override public LlmPassthroughResponse passthrough(LlmPassthroughRequest r) {
            calls.add(r);
            if (r.stream()) {
                return new LlmPassthroughResponse(200, "text/event-stream", null,
                        new java.io.ByteArrayInputStream(answer.getBytes(StandardCharsets.UTF_8)));
            }
            return new LlmPassthroughResponse(200, "application/json", answer.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static MockMvc mvc(Wire a, String defaultModel) {
        Rig r = new Rig().build();
        r.props.getOpenaiPassthrough().setDefaultModel(defaultModel);
        r.registry = new com.llmate.provider.ProviderRegistry(List.of(a));
        r.router = new LlmRouter(r.registry, r.props);
        r.gateway = new com.llmate.gateway.LlmGateway(r.router, r.registry, List.<com.llmate.filter.LlmRequestFilter>of(),
                new com.llmate.memory.LlmChatMemoryService(), r.props, new RetryPolicy(r.props), RoutingMetrics.none(),
                r.sleeps::add, () -> 0.0);
        return MockMvcBuilders.standaloneSetup(new OpenAiPassthroughController(r.gateway, r.props, new com.llmate.openai.WireIdAffinity()))
                .setControllerAdvice(new OpenAiExceptionHandler()).build();
    }

    @Test
    void jsonBodyIsForwardedWithMethodPathQueryAndTheResolvedModel() throws Exception {
        Wire a = new Wire(Set.of(LlmCapability.PASSTHROUGH));
        mvc(a, null).perform(post("/v1/fine_tuning/jobs?x=1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"a/gpt-4o\",\"training_file\":\"file-9\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("file-1"));
        LlmPassthroughRequest c = a.calls.get(0);
        assertThat(c.method()).isEqualTo("POST");
        assertThat(c.path()).isEqualTo("/fine_tuning/jobs");
        assertThat(c.query()).isEqualTo("x=1");
        assertThat(new String(c.body(), StandardCharsets.UTF_8)).contains("\"model\":\"gpt-4o\"", "\"training_file\":\"file-9\"");
    }

    @Test
    void multipartKeepsPartsAndRewritesTheModelPart() throws Exception {
        Wire a = new Wire(Set.of(LlmCapability.PASSTHROUGH));
        var model = new MockPart("model", "a/gpt-image-1".getBytes(StandardCharsets.UTF_8));
        model.getHeaders().add("Content-Disposition", "form-data; name=\"model\"");
        var image = new MockPart("image", "a.png", new byte[] {1, 2, 3});
        image.getHeaders().add("Content-Disposition", "form-data; name=\"image\"; filename=\"a.png\"");
        image.getHeaders().setContentType(MediaType.IMAGE_PNG);
        mvc(a, null).perform(multipart("/v1/images/edits").part(model).part(image)).andExpect(status().isOk());
        LlmPassthroughRequest c = a.calls.get(0);
        String body = new String(c.body(), StandardCharsets.ISO_8859_1);
        assertThat(c.contentType()).startsWith("multipart/form-data; boundary=");
        assertThat(body).contains("name=\"model\"", "\r\n\r\ngpt-image-1\r\n", "filename=\"a.png\"", "Content-Type: image/png")
                .doesNotContain("a/gpt-image-1");
    }

    @Test
    void imageEditAnswerIsPricedAndForwardedUnchanged() throws Exception {
        Wire a = new Wire(Set.of(LlmCapability.PASSTHROUGH));
        a.answer = "{\"created\":1,\"data\":[{\"b64_json\":\"AA\"},{\"b64_json\":\"BB\"}],\"size\":\"1024x1024\",\"quality\":\"high\"}";
        var model = new MockPart("model", "a/gpt-image-1".getBytes(StandardCharsets.UTF_8));
        model.getHeaders().add("Content-Disposition", "form-data; name=\"model\"");
        mvc(a, null).perform(multipart("/v1/images/edits").part(model)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2)).andExpect(jsonPath("$.size").value("1024x1024"));
    }

    @Test
    void streamedImageEditIsRelayed() throws Exception {
        Wire a = new Wire(Set.of(LlmCapability.PASSTHROUGH));
        a.answer = "data: {\"type\":\"image_edit.completed\",\"size\":\"1024x1024\"}\n\n";
        mvc(a, null).perform(post("/v1/images/edits").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/gpt-image-1\",\"prompt\":\"x\",\"stream\":true}"))
                .andExpect(status().isOk()).andExpect(content().string(a.answer));
        assertThat(a.calls.get(0).stream()).isTrue();
    }

    @Test
    void withoutModelTheDefaultModelOrAnOpenAiBadRequest() throws Exception {
        Wire a = new Wire(Set.of(LlmCapability.PASSTHROUGH));
        mvc(a, null).perform(get("/v1/files")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.param").value("model"));
        mvc(a, "a/gpt-4o").perform(get("/v1/files")).andExpect(status().isOk())
                .andExpect(content().string("{\"id\":\"file-1\",\"object\":\"file\"}"));
        assertThat(a.calls.get(0).method()).isEqualTo("GET");
        assertThat(a.calls.get(0).body()).isEmpty();
    }

    @Test
    void aDeploymentWithoutPassthroughIsRefusedInTheOpenAiShape() throws Exception {
        Wire a = new Wire(Set.of(LlmCapability.CHAT));
        mvc(a, null).perform(post("/v1/batches").contentType(MediaType.APPLICATION_JSON).content("{\"model\":\"a/gpt-4o\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"));
        assertThat(a.calls).isEmpty();
    }

    /** LiteLLM forwards /v1/responses/compact to the provider's native endpoint and refuses other providers. */
    @Test
    void responsesCompactIsForwardedToAWireDeploymentAndRefusedOtherwise() throws Exception {
        Wire a = new Wire(Set.of(LlmCapability.PASSTHROUGH));
        mvc(a, null).perform(post("/v1/responses/compact").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"a/gpt-4o\",\"input\":\"hi\"}"))
                .andExpect(status().isOk());
        assertThat(a.calls.get(0).path()).isEqualTo("/responses/compact");
        assertThat(new String(a.calls.get(0).body(), StandardCharsets.UTF_8)).contains("\"model\":\"gpt-4o\"");
        Wire b = new Wire(Set.of(LlmCapability.CHAT));
        mvc(b, null).perform(post("/v1/responses/compact").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"a/gpt-4o\",\"input\":\"hi\"}"))
                .andExpect(status().isBadRequest());
    }
}
