package com.llmate.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.llmate.model.LlmStreamChunk;
import com.llmate.model.LlmUsage;
import com.llmate.routing.RouterTestSupportAccess;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;

/** Legacy /v1/completions bridged to chat. */
class OpenAiCompletionsTest {

    private MockMvc mvc(RouterTestSupportAccess.Fixture f) {
        return MockMvcBuilders.standaloneSetup(new OpenAiCompletionsController(f.gateway()))
                .setControllerAdvice(new OpenAiExceptionHandler()).build();
    }

    @Test
    void textCompletionShapeWithOneChoicePerPrompt() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "hello");
        MockMvc m = mvc(f);
        var started = m.perform(post("/v1/completions").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/m\",\"prompt\":\"Say hi\",\"max_tokens\":5,\"echo\":true}"))
                .andExpect(request().asyncStarted()).andReturn();
        m.perform(asyncDispatch(started)).andExpect(status().isOk())
                .andExpect(jsonPath("$.object").value("text_completion"))
                .andExpect(jsonPath("$.id").value(org.hamcrest.Matchers.startsWith("cmpl-")))
                .andExpect(jsonPath("$.choices[0].text").value("Say hihello"))
                .andExpect(jsonPath("$.choices[0].finish_reason").value("stop"))
                .andExpect(jsonPath("$.usage.total_tokens").isNumber());
        assertThat(f.lastRequest().getMessages().get(0).getContent()).isEqualTo("Say hi");
        assertThat(f.lastRequest().getMaxTokens()).isEqualTo(5);
    }

    @Test
    void unsupportedOptionsAreRefused() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "x");
        MockMvc m = mvc(f);
        var started = m.perform(post("/v1/completions").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/m\",\"prompt\":\"p\",\"best_of\":3}")).andExpect(request().asyncStarted()).andReturn();
        m.perform(asyncDispatch(started)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.param").value("best_of"));
        mvc(f).perform(post("/v1/completions").contentType(MediaType.APPLICATION_JSON).content("{\"model\":\"a/m\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.param").value("prompt"));
    }

    @Test
    void nIsForwardedAndRefusedWithStream() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "x");
        MockMvc m = mvc(f);
        var started = m.perform(post("/v1/completions").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/m\",\"prompt\":\"p\",\"n\":2}")).andExpect(request().asyncStarted()).andReturn();
        m.perform(asyncDispatch(started)).andExpect(status().isOk()).andExpect(jsonPath("$.choices[0].index").value(0));
        assertThat(f.lastRequest().getProviderOptions()).containsEntry("n", 2);
        m.perform(post("/v1/completions").contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"a/m\",\"prompt\":\"p\",\"n\":2,\"stream\":true}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.param").value("n"));
    }

    @Test
    void streamsTextCompletionChunks() {
        var chunks = Flux.just(LlmStreamChunk.token("s", "a", "m", "he"), LlmStreamChunk.token("s", "a", "m", "llo"),
                LlmStreamChunk.done("s", "a", "m", LlmUsage.of(3, 2)));
        var out = OpenAiCompletionsController.sse(chunks, "m", null, true).map(e -> e.data()).collectList().block();
        assertThat(out).hasSize(5);
        assertThat(out.get(0)).contains("\"object\":\"text_completion\"").contains("\"text\":\"he\"");
        assertThat(out.get(2)).contains("\"finish_reason\":\"stop\"");
        assertThat(out.get(3)).contains("\"choices\":[]").contains("\"total_tokens\":5");
        assertThat(out.get(4)).isEqualTo("[DONE]");
    }
}
