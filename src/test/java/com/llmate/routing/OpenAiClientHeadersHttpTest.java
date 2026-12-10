package com.llmate.routing;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.llmate.config.LlmateProperties;
import com.llmate.model.*;
import com.llmate.openai.OpenAiController;
import com.llmate.openai.OpenAiExceptionHandler;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderClientFactory;
import com.llmate.provider.ProviderRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * OpenAI SDKs send {@code Authorization}, {@code Idempotency-Key}, {@code OpenAI-Organization},
 * {@code OpenAI-Project} and {@code X-Stainless-*} headers. LLMate has no auth (D3), so these must be accepted and
 * ignored: the request succeeds and the body is the normal OpenAI-shaped answer (section 10 of the parity TODO).
 */
class OpenAiClientHeadersHttpTest {

    static final class SpeechAdapter implements LlmProviderAdapter {
        @Override public String providerId() { return "openai-compatible"; }
        @Override public Set<LlmCapability> capabilities() { return Set.of(LlmCapability.AUDIO_TTS); }
        @Override public LlmChatResponse chat(LlmChatRequest r) { throw new UnsupportedOperationException(); }
        @Override public LlmTtsResponse textToSpeech(LlmTtsRequest r) {
            return new LlmTtsResponse("openai-compatible", r.getModel(), new byte[] {1, 2}, r.getResponseFormat());
        }
    }

    static final class SpeechFactory implements ProviderClientFactory {
        @Override public String providerType() { return "openai-compatible"; }
        @Override public LlmProviderAdapter create(com.llmate.routing.Deployment d) { return new SpeechAdapter(); }
    }

    @Test
    void clientAuthAndSdkHeadersAreAcceptedAndIgnored() throws Exception {
        var e = new LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("tts-1");
        e.setBaseUrl("http://x");
        LlmateProperties props = new LlmateProperties();
        props.setModelList(new ArrayList<>(List.of(e)));
        ProviderRegistry registry = new ProviderRegistry(List.of());
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(new SpeechFactory()), () -> 0.0);
        LlmRouter router = new LlmRouter(registry, props, dr);
        var gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props),
                RoutingMetrics.none(), d -> { }, () -> 0.0);
        MockMvc m = MockMvcBuilders.standaloneSetup(new OpenAiController(gateway, props))
                .setControllerAdvice(new OpenAiExceptionHandler()).build();

        m.perform(post("/v1/audio/speech").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer sk-not-checked")
                        .header("Idempotency-Key", "idem-1")
                        .header("OpenAI-Organization", "org-x")
                        .header("OpenAI-Project", "proj-x")
                        .header("X-Stainless-Lang", "js")
                        .header("X-Stainless-Package-Version", "6.0.0")
                        .content("{\"model\":\"g\",\"input\":\"hello\",\"voice\":\"nova\"}"))
                .andExpect(status().isOk());
    }
}
