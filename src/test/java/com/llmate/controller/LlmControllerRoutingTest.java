package com.llmate.controller;

import com.llmate.advice.GlobalExceptionHandler;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.routing.RouterTestSupportAccess;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Controller level checks: routing headers, dry-run, error status mapping. */
class LlmControllerRoutingTest {

    private static final String CHAT = "{\"provider\":\"a\",\"model\":\"m\","
            + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

    private MockMvc mvc(RouterTestSupportAccess.Fixture f) {
        LlmController c = new LlmController(f.gateway(), f.registry(), f.props(), java.util.Optional.empty(),
                f.router());
        return MockMvcBuilders.standaloneSetup(c).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void chatReturnsRoutingHeaders() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "hello");
        mvc(f).perform(post("/api/v1/chat").contentType(MediaType.APPLICATION_JSON).content(CHAT))
                .andExpect(status().isOk())
                .andExpect(header().string("x-llmate-served-by", "a/m"))
                .andExpect(header().string("x-llmate-fallback-depth", "0"))
                .andExpect(header().string("x-llmate-retries", "0"))
                .andExpect(header().string("x-llmate-attempted", "a/m"));
    }

    @Test
    void dryRunDoesNotCallTheProvider() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "hello");
        mvc(f).perform(post("/api/v1/route/dry-run").contentType(MediaType.APPLICATION_JSON).content(CHAT))
                .andExpect(status().isOk());
        org.assertj.core.api.Assertions.assertThat(f.callCount()).isZero();
    }

    @Test
    void rateLimitFailureMapsTo429() throws Exception {
        var f = RouterTestSupportAccess.failing("a",
                new LlmProviderException("a", "slow down", 429, LlmFailureKind.RATE_LIMIT, null, null));
        mvc(f).perform(post("/api/v1/chat").contentType(MediaType.APPLICATION_JSON).content(CHAT))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error").exists());
    }
}
