package com.llmate.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.routing.RouterTestSupportAccess;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** /v1/*: OpenAI wire format (shapes from the OpenAPI examples), served through the normal routing path. */
class OpenAiControllerTest {

    private static final String CHAT = "{\"model\":\"a/m\",\"messages\":["
            + "{\"role\":\"developer\",\"content\":\"be brief\"},{\"role\":\"user\",\"content\":\"hi\"}],"
            + "\"max_completion_tokens\":50,\"unknown_new_field\":1}";

    private MockMvc mvc(RouterTestSupportAccess.Fixture f) {
        return MockMvcBuilders.standaloneSetup(new OpenAiController(f.gateway(), f.props()))
                .setControllerAdvice(new OpenAiExceptionHandler()).build();
    }

    private MvcResult run(MockMvc m, org.springframework.test.web.servlet.RequestBuilder rb) throws Exception {
        MvcResult r = m.perform(rb).andExpect(request().asyncStarted()).andReturn();
        return m.perform(asyncDispatch(r)).andReturn();
    }

    @Test
    void chatCompletionHasTheOpenAiShape() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "hello");
        MockMvc m = mvc(f);
        var res = run(m, post("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON).content(CHAT));
        assertThat(res.getResponse().getStatus()).isEqualTo(200);
        String json = res.getResponse().getContentAsString();
        var ctx = com.jayway.jsonpath.JsonPath.parse(json);
        assertThat((String) ctx.read("$.object")).isEqualTo("chat.completion");
        assertThat((String) ctx.read("$.id")).startsWith("chatcmpl-");
        assertThat((Number) ctx.read("$.created")).isNotNull();
        assertThat((String) ctx.read("$.choices[0].message.role")).isEqualTo("assistant");
        assertThat((String) ctx.read("$.choices[0].message.content")).isEqualTo("hello");
        assertThat((String) ctx.read("$.choices[0].finish_reason")).isEqualTo("stop");
        assertThat((Integer) ctx.read("$.usage.prompt_tokens")).isEqualTo(1);
        assertThat((Integer) ctx.read("$.usage.prompt_tokens_details.cached_tokens")).isZero();
        // developer role became system, max_completion_tokens used, no temperature default injected
        var sent = f.lastRequest();
        assertThat(sent.getMessages().get(0).getRole()).isEqualTo(com.llmate.model.MessageRole.SYSTEM);
        assertThat(sent.getMaxTokens()).isEqualTo(50);
        assertThat(sent.getTemperature()).isNull();
    }

    @Test
    void noMaxTokensDefaultIsInjected() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "x");
        run(mvc(f), post("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"));
        assertThat(f.lastRequest().getMaxTokens()).isNull();
    }

    @Test
    void streamsChunksUsageAndDone() throws Exception {
        var f = RouterTestSupportAccess.streaming("a", "he", "llo");
        String body = "{\"model\":\"a/m\",\"stream\":true,\"stream_options\":{\"include_usage\":true},"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        var res = run(mvc(f), post("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON).content(body));
        assertThat(res.getResponse().getContentType()).startsWith("text/event-stream");
    }

    @Test
    void sseEventsFollowTheChunkFormat() {
        var chunks = reactor.core.publisher.Flux.just(
                com.llmate.model.LlmStreamChunk.token("s", "a", "m", "he"),
                com.llmate.model.LlmStreamChunk.token("s", "a", "m", "llo"),
                com.llmate.model.LlmStreamChunk.done("s", "a", "m", com.llmate.model.LlmUsage.of(3, 2)));
        var out = OpenAiController.sse(chunks, "m", true).map(e -> e.data()).collectList().block();
        assertThat(out).hasSize(5);
        assertThat(out.get(0)).contains("\"object\":\"chat.completion.chunk\"")
                .contains("\"delta\":{\"role\":\"assistant\",\"content\":\"he\"}")
                .contains("\"finish_reason\":null");
        assertThat(out.get(1)).contains("\"delta\":{\"content\":\"llo\"}");
        assertThat(out.get(2)).contains("\"delta\":{}").contains("\"finish_reason\":\"stop\"");
        assertThat(out.get(3)).contains("\"choices\":[]").contains("\"prompt_tokens\":3").contains("\"total_tokens\":5");
        assertThat(out.get(4)).isEqualTo("[DONE]");
        // without include_usage there is no usage chunk
        var plain = OpenAiController.sse(chunks, "m", false).map(e -> e.data()).collectList().block();
        assertThat(plain).hasSize(4);
    }

    @Test
    void streamedToolCallsCarryAnIndexAndFinishWithToolCalls() {
        var call = new com.llmate.model.LlmToolCall("call_1", "get_weather", "{\"city\":\"Paris\"}");
        var tool = new com.llmate.model.LlmStreamChunk("s", "a", "m", "", false, null, null, java.util.List.of(call));
        var chunks = reactor.core.publisher.Flux.just(tool, com.llmate.model.LlmStreamChunk.done("s", "a", "m", null));
        var out = OpenAiController.sse(chunks, "m", false).map(e -> e.data()).collectList().block();
        assertThat(out.get(0)).contains("\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\"");
        assertThat(out.get(1)).contains("\"finish_reason\":\"tool_calls\"");
    }

    @Test
    void streamReportsLengthFinishReason() {
        var last = com.llmate.model.LlmStreamChunk.builder().id("s").provider("a").model("m").deltaContent("")
                .finished(true).finishReason("length").build();
        var out = OpenAiController.sse(reactor.core.publisher.Flux.just(last), "m", false).map(e -> e.data()).collectList().block();
        assertThat(out.get(0)).contains("\"finish_reason\":\"length\"");
    }

    @Test
    void errorsUseTheOpenAiBody() throws Exception {
        var f = RouterTestSupportAccess.failing("a",
                new LlmProviderException("a", "slow down", 429, LlmFailureKind.RATE_LIMIT, null, null));
        var res = run(mvc(f), post("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"));
        assertThat(res.getResponse().getStatus()).isEqualTo(429);
        assertThat(res.getResponse().getContentAsString()).contains("\"error\"").contains("rate_limit_error");

        mvc(f).perform(post("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON).content("{\"model\":\"a/m\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"))
                .andExpect(jsonPath("$.error.param").value("messages"));
    }

    @Test
    void modelsListsGroupsAndUnknownIs404() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "x");
        f.props().getRouting().getAliases().put("fast", "a/m");
        MockMvc m = mvc(f);
        m.perform(get("/v1/models")).andExpect(status().isOk())
                .andExpect(jsonPath("$.object").value("list"))
                .andExpect(jsonPath("$.data[0].object").value("model"))
                .andExpect(jsonPath("$.data[0].owned_by").isString())
                .andExpect(jsonPath("$.data[0].created").value(1677610602));
        m.perform(get("/v1/models/fast")).andExpect(status().isOk())
                .andExpect(jsonPath("$.owned_by").value("llmate"));
        m.perform(get("/v1/models/nope")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("model_not_found"));
    }

    @Test
    void ownedByIsTheProviderTypeOfAConfiguredGroup() throws Exception {
        MockMvc m = mvc(RouterTestSupportAccess.scriptedGroup("g", "x", "grp"));
        m.perform(get("/v1/models/grp")).andExpect(status().isOk())
                .andExpect(jsonPath("$.owned_by").value("openai-compatible"));
        m.perform(get("/v1/models")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].owned_by").value("openai-compatible"));
    }

    @Test
    void legacyFunctionsBecomeToolsAndExtraFieldsPassThrough() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "x");
        run(mvc(f), post("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON).content(
                "{\"model\":\"a/m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                        + "\"functions\":[{\"name\":\"get_weather\",\"parameters\":{\"type\":\"object\"}}],"
                        + "\"function_call\":{\"name\":\"get_weather\"},\"frequency_penalty\":0.5,\"metadata\":{\"tags\":[\"t\"]}}"));
        var sent = f.lastRequest();
        assertThat(sent.getTools()).hasSize(1);
        assertThat(sent.getTools().get(0)).containsKey("function");
        assertThat(sent.getToolChoice()).isEqualTo(java.util.Map.of("type", "function", "function", java.util.Map.of("name", "get_weather")));
        assertThat(sent.getProviderOptions()).containsEntry("frequency_penalty", 0.5).containsKey("metadata");
    }

    @Test
    void rateLimitHeadersCountDownTheServingDeployment() {
        var e = new com.llmate.config.LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("m");
        e.setBaseUrl("http://x");
        e.setApiKey("k");
        e.setRpm(10);
        e.setTpm(1000);
        var props = new com.llmate.config.LlmateProperties();
        props.setModelList(new java.util.ArrayList<>(java.util.List.of(e)));
        var dr = new com.llmate.routing.DeploymentRegistry(props, new com.llmate.provider.ProviderRegistry(java.util.List.of()),
                java.util.List.of(new com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter.Factory()), () -> 0.0);
        var d = dr.deployments("g").get(0);
        String key = d.id() + "/" + d.model();
        dr.stats().begin(key);
        dr.stats().addUsage(key, com.llmate.model.LlmUsage.of(30, 20));
        var h = OpenAiController.rateLimitHeaders(dr, key);
        assertThat(h).containsEntry("x-ratelimit-limit-requests", "10").containsEntry("x-ratelimit-remaining-requests", "9")
                .containsEntry("x-ratelimit-limit-tokens", "1000").containsKey("x-ratelimit-remaining-tokens")
                .containsEntry("x-ratelimit-reset-requests", "60s");
        assertThat(OpenAiController.rateLimitHeaders(dr, "plain-provider/m")).isEmpty();
    }

    @Test
    void nIsForwardedAsProviderOptionAndRefusedWithStream() {
        var req = OpenAiController.toChatRequest(java.util.Map.of("model", "m", "n", 3,
                "messages", java.util.List.of(java.util.Map.of("role", "user", "content", "hi"))), java.util.Map.of());
        assertThat(req.getProviderOptions()).containsEntry("n", 3);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> OpenAiController.toChatRequest(java.util.Map.of("model", "m", "n", 2,
                "stream", true, "messages", java.util.List.of(java.util.Map.of("role", "user", "content", "hi"))), java.util.Map.of()))
                .isInstanceOf(OpenAiController.OpenAiBadRequest.class);
    }

    @Test
    void toolChoiceIsValidatedAndNormalised() {
        var msgs = java.util.List.of(java.util.Map.of("role", "user", "content", "hi"));
        var req = OpenAiController.toChatRequest(java.util.Map.of("model", "m", "messages", msgs,
                "tool_choice", java.util.Map.of("type", "none")), java.util.Map.of());
        assertThat(req.getToolChoice()).isEqualTo("none");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> OpenAiController.toChatRequest(java.util.Map.of("model", "m",
                "messages", msgs, "tool_choice", java.util.Map.of("type", "function")), java.util.Map.of()))
                .isInstanceOf(OpenAiController.OpenAiBadRequest.class).hasMessageContaining("Invalid tool choice");
    }
}
