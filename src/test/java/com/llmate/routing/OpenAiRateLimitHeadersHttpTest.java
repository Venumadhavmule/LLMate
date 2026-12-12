package com.llmate.routing;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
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
 * The {@code x-ratelimit-*} headers of the {@code /v1} speech endpoint, served by a deployment with an rpm cap
 * (round 24 added them to speech, moderations and images; this is the HTTP-level check).
 */
class OpenAiRateLimitHeadersHttpTest {

    static final class SpeechAdapter implements LlmProviderAdapter {
        @Override public String providerId() { return "openai-compatible"; }
        @Override public Set<LlmCapability> capabilities() { return Set.of(LlmCapability.AUDIO_TTS); }
        @Override public LlmChatResponse chat(LlmChatRequest r) { throw new UnsupportedOperationException(); }
        @Override public LlmTtsResponse textToSpeech(LlmTtsRequest r) {
            return new LlmTtsResponse("openai-compatible", r.getModel(), new byte[] {1}, r.getResponseFormat());
        }
    }

    static final class SpeechFactory implements ProviderClientFactory {
        @Override public String providerType() { return "openai-compatible"; }
        @Override public LlmProviderAdapter create(com.llmate.routing.Deployment d) { return new SpeechAdapter(); }
    }

    @Test
    void speechCarriesTheRpmAndTpmOfTheServingDeployment() throws Exception {
        var e = new LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("tts-1");
        e.setBaseUrl("http://x");
        e.setRpm(10);
        e.setTpm(1000);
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
                        .content("{\"model\":\"g\",\"input\":\"hello\",\"voice\":\"nova\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("x-ratelimit-limit-requests", "10"))
                .andExpect(header().string("x-ratelimit-remaining-requests", "9"))
                .andExpect(header().string("x-ratelimit-limit-tokens", "1000"))
                .andExpect(header().string("x-ratelimit-reset-requests", "60s"));
    }
}
