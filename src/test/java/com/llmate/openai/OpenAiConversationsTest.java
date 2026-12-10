package com.llmate.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.llmate.routing.RouterTestSupportAccess;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** /v1/conversations and the {@code conversation} parameter of /v1/responses. */
class OpenAiConversationsTest {

    private static final MediaType J = MediaType.APPLICATION_JSON;

    @Test
    void conversationLifecycleAndResponsesAppendToIt() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "hello");
        var conversations = new ConversationStore();
        MockMvc m = MockMvcBuilders.standaloneSetup(
                        new OpenAiConversationsController(conversations),
                        new OpenAiResponsesController(f.gateway(), new ResponseStore(), conversations))
                .setControllerAdvice(new OpenAiExceptionHandler()).build();

        String created = m.perform(post("/v1/conversations").contentType(J).content(
                "{\"metadata\":{\"topic\":\"demo\"},\"items\":[{\"type\":\"message\",\"role\":\"user\",\"content\":\"hi\"}]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.object").value("conversation"))
                .andExpect(jsonPath("$.metadata.topic").value("demo")).andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(created, "$.id");
        assertThat(id).startsWith("conv_");

        var started = m.perform(post("/v1/responses").contentType(J)
                .content("{\"model\":\"a/m\",\"conversation\":\"" + id + "\",\"input\":\"again\"}"))
                .andExpect(request().asyncStarted()).andReturn();
        m.perform(asyncDispatch(started)).andExpect(status().isOk()).andExpect(jsonPath("$.conversation.id").value(id));
        assertThat(f.lastRequest().getMessages()).extracting(x -> x.getContent()).containsExactly("hi", "again");

        // the conversation now holds: hi, again, hello (asc)
        m.perform(get("/v1/conversations/" + id + "/items").param("order", "asc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[2].content[0].text").value("hello")).andExpect(jsonPath("$.has_more").value(false));
        String page = m.perform(get("/v1/conversations/" + id + "/items").param("order", "asc").param("limit", "1"))
                .andExpect(jsonPath("$.has_more").value(true)).andReturn().getResponse().getContentAsString();
        String first = JsonPath.read(page, "$.last_id");
        m.perform(get("/v1/conversations/" + id + "/items").param("order", "asc").param("after", first).param("limit", "5"))
                .andExpect(jsonPath("$.data.length()").value(2));
        m.perform(get("/v1/conversations/" + id + "/items/" + first)).andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].text").value("hi"));

        m.perform(post("/v1/conversations/" + id + "/items").contentType(J)
                .content("{\"items\":[{\"type\":\"message\",\"role\":\"user\",\"content\":\"extra\"}]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].id").isString());
        m.perform(delete("/v1/conversations/" + id + "/items/" + first)).andExpect(status().isOk());
        m.perform(get("/v1/conversations/" + id + "/items/" + first)).andExpect(status().isNotFound());
        m.perform(post("/v1/conversations/" + id).contentType(J).content("{\"metadata\":{\"k\":\"v\"}}"))
                .andExpect(jsonPath("$.metadata.k").value("v"));

        m.perform(delete("/v1/conversations/" + id)).andExpect(jsonPath("$.deleted").value(true))
                .andExpect(jsonPath("$.object").value("conversation.deleted"));
        m.perform(get("/v1/conversations/" + id)).andExpect(status().isNotFound());
        m.perform(post("/v1/responses").contentType(J)
                .content("{\"model\":\"a/m\",\"conversation\":\"" + id + "\",\"input\":\"x\"}"))
                .andExpect(status().isNotFound());
    }
}
