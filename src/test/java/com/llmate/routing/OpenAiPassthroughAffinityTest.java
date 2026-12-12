package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.llmate.config.LlmateProperties;
import com.llmate.model.*;
import com.llmate.openai.OpenAiExceptionHandler;
import com.llmate.openai.OpenAiPassthroughController;
import com.llmate.openai.WireIdAffinity;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderClientFactory;
import com.llmate.provider.ProviderRegistry;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Id affinity (plan slice F): an object created on deployment B is read on B, without fallback. */
class OpenAiPassthroughAffinityTest {

    static final class Wire implements LlmProviderAdapter {
        final String id;
        final List<String> calls = new ArrayList<>();

        Wire(String id) {
            this.id = id;
        }

        @Override public String providerId() { return id; }
        @Override public Set<LlmCapability> capabilities() { return Set.of(LlmCapability.PASSTHROUGH); }
        @Override public LlmChatResponse chat(LlmChatRequest r) { throw new UnsupportedOperationException(); }
        @Override public LlmPassthroughResponse passthrough(LlmPassthroughRequest r) {
            calls.add(r.method() + " " + r.path());
            return new LlmPassthroughResponse(200, "application/json", ("{\"id\":\"file-" + id + "\"}").getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void getOfAnIdGoesToTheDeploymentThatCreatedIt() throws Exception {
        LlmateProperties props = new LlmateProperties();
        List<LlmateProperties.ModelEntry> entries = new ArrayList<>();
        for (String m : List.of("m-a", "m-b")) {
            var e = new LlmateProperties.ModelEntry();
            e.setName("g");
            e.setModel(m);
            e.setBaseUrl("http://x");
            entries.add(e);
        }
        props.setModelList(entries);
        Map<String, Wire> made = new LinkedHashMap<>();
        ProviderClientFactory factory = new ProviderClientFactory() {
            @Override public String providerType() { return "openai-compatible"; }
            @Override public LlmProviderAdapter create(com.llmate.routing.Deployment d) {
                return made.computeIfAbsent(d.id(), Wire::new);
            }
        };
        ProviderRegistry registry = new ProviderRegistry(List.of());
        double[] rnd = {0.1};
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(factory), () -> rnd[0]);
        LlmRouter router = new LlmRouter(registry, props, dr);
        var gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(), new com.llmate.memory.LlmChatMemoryService(),
                props, new RetryPolicy(props), RoutingMetrics.none(), d -> { }, () -> 0.0);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new OpenAiPassthroughController(gateway, props, new WireIdAffinity()))
                .setControllerAdvice(new OpenAiExceptionHandler()).build();

        // the random pick lands on the second deployment for the create call
        rnd[0] = 0.99;
        mvc.perform(post("/v1/files").contentType(MediaType.APPLICATION_JSON).content("{\"model\":\"g\"}"))
                .andExpect(status().isOk());
        String creator = made.values().stream().filter(w -> !w.calls.isEmpty()).findFirst().orElseThrow().id;
        String other = made.keySet().stream().filter(k -> !k.equals(creator)).findFirst().orElseThrow();

        // a later read without model and with a random pick on the other one still goes to the creator
        rnd[0] = creator.endsWith("-1") ? 0.99 : 0.01;
        mvc.perform(get("/v1/files/file-" + creator)).andExpect(status().isOk());
        assertThat(made.get(creator).calls).containsExactly("POST /files", "GET /files/file-" + creator);
        assertThat(made.get(other).calls).isEmpty();
    }
}
