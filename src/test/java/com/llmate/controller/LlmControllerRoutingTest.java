package com.llmate.controller;

import com.llmate.advice.GlobalExceptionHandler;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.routing.RouterTestSupportAccess;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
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
    void modelsMarksRoutingGroupsWithTheirMembersAndPriorities() {
        var rg = new com.llmate.config.LlmateProperties.RoutingConfig.RoutingGroup();
        rg.setName("all");
        rg.setMembers(java.util.List.of("slow", "fast"));
        rg.setPriorityMode(true);
        rg.setMemberPriorities(java.util.Map.of("fast", 1));
        @SuppressWarnings("unchecked")
        var view = (java.util.Map<String, Object>) LlmController.routingGroupsView(java.util.List.of(rg)).get("all");
        org.assertj.core.api.Assertions.assertThat(view)
                .containsEntry("members", java.util.List.of("slow", "fast"))
                .containsEntry("priorityMode", true)
                .containsEntry("memberPriorities", java.util.Map.of("fast", 1));
        org.assertj.core.api.Assertions.assertThat(LlmController.routingGroupsView(java.util.List.of())).isEmpty();
    }

    @Test
    void providersShowTheSpendOfTheirBudgetAndNonChatSpendIsRecorded() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "hello");
        var budgets = f.gateway().router().deployments().budgets();
        budgets.set("provider:a", new com.llmate.routing.Budgets.Limit(10.0, java.time.Duration.ofDays(1)));
        MockMvc m = mvc(f);
        m.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/providers"))
                .andExpect(jsonPath("$[0].budget.limit").value(10.0))
                .andExpect(jsonPath("$[0].budget.spent").value(0.0))
                .andExpect(jsonPath("$[0].budget.remaining").value(10.0));
        f.gateway().recordSpendOfServed("a/m", 2.5); // an embedding, image or speech call
        f.gateway().recordSpendOfServed("a/m", null);
        f.gateway().recordSpendOfServed("cache", 9.0);
        m.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/providers"))
                .andExpect(jsonPath("$[0].budget.spent").value(2.5))
                .andExpect(jsonPath("$[0].budget.remaining").value(7.5));
    }

    @Test
    void healthShowsSharedStoreState() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "hello");
        LlmController c = new LlmController(f.gateway(), f.registry(), f.props(), java.util.Optional.empty(), f.router());
        MockMvc m = MockMvcBuilders.standaloneSetup(c).build();
        m.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/health"))
                .andExpect(jsonPath("$.store.type").value("memory"))
                .andExpect(jsonPath("$.store.alive").doesNotExist());

        f.props().getStore().setType("redis");
        c.setSharedStore(new com.llmate.store.GuardedStore(new com.llmate.store.InMemorySharedStore(), "t"));
        m.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/health"))
                .andExpect(jsonPath("$.store.type").value("redis"))
                .andExpect(jsonPath("$.store.breaker").value("closed"))
                .andExpect(jsonPath("$.store.alive").value(true));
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
    void streamEndpointsCarryThePrimaryTargetHeader() throws Exception {
        var f = RouterTestSupportAccess.streaming("a", "he", "llo");
        for (String path : new String[] {"/api/v1/chat/stream", "/api/v1/chat/stream/json"}) {
            var res = mvc(f).perform(post(path).contentType(MediaType.APPLICATION_JSON).content(CHAT))
                    .andExpect(request().asyncStarted()).andReturn();
            mvc(f).perform(asyncDispatch(res)).andExpect(status().isOk())
                    .andExpect(header().string("x-llmate-primary", "a/m"));
        }
    }

    @Test
    void routingObjectOnlyWhenAsked() throws Exception {
        var f = RouterTestSupportAccess.scripted("a", "hello");
        mvc(f).perform(post("/api/v1/chat").contentType(MediaType.APPLICATION_JSON).content(CHAT))
                .andExpect(jsonPath("$.routing").doesNotExist());
        String asked = "{\"provider\":\"a\",\"model\":\"m\",\"providerOptions\":{\"include_routing\":true},"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        mvc(f).perform(post("/api/v1/chat").contentType(MediaType.APPLICATION_JSON).content(asked))
                .andExpect(jsonPath("$.routing.servedBy").value("a/m"))
                .andExpect(jsonPath("$.routing.retries").value(0))
                .andExpect(jsonPath("$.routing.attempted[0]").value("a/m"));
    }

    @Test
    void cacheHitIsReportedInHeadersAndRoutingObject() throws Exception {
        var f = RouterTestSupportAccess.scriptedCached("a", "hello");
        String asked = "{\"provider\":\"a\",\"model\":\"m\",\"providerOptions\":{\"include_routing\":true},"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        mvc(f).perform(post("/api/v1/chat").contentType(MediaType.APPLICATION_JSON).content(asked))
                .andExpect(header().doesNotExist("x-llmate-cache-hit"))
                .andExpect(header().exists("x-llmate-cache-key"))
                .andExpect(jsonPath("$.routing.cacheHit").doesNotExist());
        mvc(f).perform(post("/api/v1/chat").contentType(MediaType.APPLICATION_JSON).content(asked))
                .andExpect(header().string("x-llmate-cache-hit", "true"))
                .andExpect(header().exists("x-llmate-cache-key"))
                .andExpect(jsonPath("$.routing.cacheHit").value(true));
        org.assertj.core.api.Assertions.assertThat(f.callCount()).isEqualTo(1);
    }

    @Test
    void typedCacheFieldAndCacheControlHeaderSkipTheCache() throws Exception {
        var f = RouterTestSupportAccess.scriptedCached("a", "hello");
        String plain = CHAT;
        mvc(f).perform(post("/api/v1/chat").contentType(MediaType.APPLICATION_JSON).content(plain));
        String typed = "{\"provider\":\"a\",\"model\":\"m\",\"cache\":{\"no-cache\":true},"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        mvc(f).perform(post("/api/v1/chat").contentType(MediaType.APPLICATION_JSON).content(typed))
                .andExpect(header().doesNotExist("x-llmate-cache-hit"));
        mvc(f).perform(post("/api/v1/chat").contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-cache")
                .content(plain)).andExpect(header().doesNotExist("x-llmate-cache-hit"));
        mvc(f).perform(post("/api/v1/chat").contentType(MediaType.APPLICATION_JSON).content(plain))
                .andExpect(header().string("x-llmate-cache-hit", "true"));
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
