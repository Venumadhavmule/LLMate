package com.llmate.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.llmate.model.LlmStreamChunk;
import com.llmate.model.LlmToolCall;
import com.llmate.model.LlmUsage;
import com.llmate.model.MessageRole;
import com.llmate.routing.RouterTestSupportAccess;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;

/** /v1/responses: stateless Responses API bridged to chat (shapes from the OpenAPI examples). */
class OpenAiResponsesControllerTest {

    private MockMvc mvc(RouterTestSupportAccess.Fixture f) {
        return MockMvcBuilders.standaloneSetup(new OpenAiResponsesController(f.gateway()))
                .setControllerAdvice(new OpenAiExceptionHandler()).build();
    }

    @Test
    void blockingResponseHasOutputItemsAndUsage() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "hello");
        MockMvc m = mvc(f);
        var started = m.perform(post("/v1/responses").contentType(MediaType.APPLICATION_JSON).content(
                "{\"model\":\"a/m\",\"instructions\":\"be brief\",\"max_output_tokens\":40,\"input\":["
                        + "{\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":\"hi\"}]}]}"))
                .andExpect(request().asyncStarted()).andReturn();
        m.perform(asyncDispatch(started)).andExpect(status().isOk())
                .andExpect(jsonPath("$.object").value("response"))
                .andExpect(jsonPath("$.status").value("completed"))
                .andExpect(jsonPath("$.output[0].type").value("message"))
                .andExpect(jsonPath("$.output[0].content[0].type").value("output_text"))
                .andExpect(jsonPath("$.output[0].content[0].text").value("hello"))
                .andExpect(jsonPath("$.usage.input_tokens").value(1))
                .andExpect(jsonPath("$.usage.input_tokens_details.cached_tokens").value(0));
        var sent = f.lastRequest();
        assertThat(sent.getMessages().get(0).getRole()).isEqualTo(MessageRole.SYSTEM);
        assertThat(sent.getMessages().get(1).getContent()).isEqualTo("hi");
        assertThat(sent.getMaxTokens()).isEqualTo(40);
    }

    @Test
    void functionCallItemsRoundTripIntoChatMessages() {
        Map<String, Object> body = Map.of("model", "m", "input", List.of(
                Map.of("role", "user", "content", "weather?"),
                Map.of("type", "function_call", "call_id", "c1", "name", "get_weather", "arguments", "{\"city\":\"Paris\"}"),
                Map.of("type", "function_call_output", "call_id", "c1", "output", "sunny")),
                "tools", List.of(Map.of("type", "function", "name", "get_weather", "parameters", Map.of("type", "object"))),
                "tool_choice", Map.of("type", "function", "name", "get_weather"),
                "text", Map.of("format", Map.of("type", "json_object")),
                "reasoning", Map.of("effort", "low"));
        Map<String, Object> chat = OpenAiResponsesController.toChatBody(body, List.of());
        List<?> msgs = (List<?>) chat.get("messages");
        assertThat(msgs).hasSize(3);
        assertThat(((Map<?, ?>) msgs.get(1)).get("tool_calls")).asList().hasSize(1);
        assertThat(((Map<?, ?>) msgs.get(2)).get("role")).isEqualTo("tool");
        assertThat(((Map<?, ?>) ((List<?>) chat.get("tools")).get(0)).get("function")).isInstanceOf(Map.class);
        assertThat(chat.get("tool_choice")).isEqualTo(Map.of("type", "function", "function", Map.of("name", "get_weather")));
        assertThat(chat.get("reasoning_effort")).isEqualTo("low");
        assertThat(chat.get("response_format")).isEqualTo(Map.of("type", "json_object"));
    }

    @Test
    void unsupportedFeaturesAreRefusedInOpenAiShape() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "x");
        mvc(f).perform(post("/v1/responses").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/m\",\"input\":\"hi\",\"previous_response_id\":\"resp_1\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.param").value("previous_response_id"))
                .andExpect(jsonPath("$.error.code").value("not_found"));
        mvc(f).perform(post("/v1/responses").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/m\",\"input\":\"hi\",\"tools\":[{\"type\":\"web_search\"}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.param").value("tools"));
    }

    @Test
    void streamEmitsTypedEventsWithSequenceNumbers() {
        var call = new LlmToolCall("c1", "get_weather", "{\"a\":1}");
        var chunks = Flux.just(
                LlmStreamChunk.token("s", "a", "m", "he"),
                LlmStreamChunk.token("s", "a", "m", "llo"),
                new LlmStreamChunk("s", "a", "m", "", false, null, null, List.of(call)),
                LlmStreamChunk.done("s", "a", "m", LlmUsage.of(3, 2)));
        var events = OpenAiResponsesController.sse(chunks, Map.of("model", "m"), "m", "resp_1", (r, a) -> { }).collectList().block();
        List<String> types = events.stream().map(e -> e.event()).toList();
        assertThat(types).containsExactly("response.created", "response.in_progress", "response.output_item.added",
                "response.content_part.added", "response.output_text.delta", "response.output_text.delta",
                "response.output_text.done", "response.content_part.done", "response.output_item.done",
                "response.output_item.added", "response.function_call_arguments.delta",
                "response.function_call_arguments.done", "response.output_item.done", "response.completed");
        assertThat(events.get(4).data()).contains("\"delta\":\"he\"").contains("\"sequence_number\":4");
        assertThat(events.get(13).data()).contains("\"status\":\"completed\"").contains("\"output_index\":1".isEmpty() ? "" : "\"input_tokens\":3")
                .contains("\"text\":\"hello\"").contains("\"call_id\":\"c1\"");
    }

    private String call(MockMvc m, String json) throws Exception {
        var started = m.perform(post("/v1/responses").contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(request().asyncStarted()).andReturn();
        return m.perform(asyncDispatch(started)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    @Test
    void storedResponseChainsRetrievesListsInputAndDeletes() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "hello");
        MockMvc m = mvc(f);
        String first = call(m, "{\"model\":\"a/m\",\"instructions\":\"be brief\",\"input\":\"hi\"}");
        String id = com.jayway.jsonpath.JsonPath.read(first, "$.id");

        m.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/responses/" + id))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.output[0].content[0].text").value("hello"));
        m.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/responses/" + id + "/input_items"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.object").value("list"))
                .andExpect(jsonPath("$.data[0].content[0].text").value("hi")).andExpect(jsonPath("$.has_more").value(false));

        // second turn: history = user "hi" + assistant "hello", new instructions replace the old ones
        call(m, "{\"model\":\"a/m\",\"instructions\":\"be long\",\"previous_response_id\":\"" + id + "\",\"input\":\"again\"}");
        var msgs = f.lastRequest().getMessages();
        assertThat(msgs).extracting(x -> x.getContent()).containsExactly("be long", "hi", "hello", "again");

        // store=false is not kept
        String ephemeral = call(m, "{\"model\":\"a/m\",\"input\":\"x\",\"store\":false}");
        String eid = com.jayway.jsonpath.JsonPath.read(ephemeral, "$.id");
        m.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/responses/" + eid))
                .andExpect(status().isNotFound());

        m.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/v1/responses/" + id))
                .andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(true));
        m.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/responses/" + id))
                .andExpect(status().isNotFound());
        m.perform(post("/v1/responses/" + eid + "/cancel")).andExpect(status().isNotFound());
    }

    @Test
    void inputTokensEstimatesThePrompt() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "x");
        mvc(f).perform(post("/v1/responses/input_tokens").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/m\",\"input\":\"hello there\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.object").value("response.input_tokens"))
                .andExpect(jsonPath("$.input_tokens").isNumber());
    }
}
