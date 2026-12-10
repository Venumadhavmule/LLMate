package com.llmate.routing;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.llmate.model.*;
import com.llmate.openai.OpenAiController;
import com.llmate.openai.OpenAiExceptionHandler;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.routing.RouterTestSupport.Rig;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** POST /v1/embeddings: OpenAI list envelope, usage, base64 encoding, error shape. */
class OpenAiEmbeddingsEndpointTest {

    static final class EmbAdapter implements LlmProviderAdapter {
        @Override public String providerId() { return "a"; }
        @Override public Set<LlmCapability> capabilities() { return Set.of(LlmCapability.EMBEDDINGS, LlmCapability.MODERATION, LlmCapability.IMAGE_GENERATION); }
        @Override public LlmChatResponse chat(LlmChatRequest r) { throw new UnsupportedOperationException(); }
        @Override public LlmModerationResponse moderate(LlmModerationRequest r) {
            return LlmModerationResponse.builder().provider("a").model(r.getModel()).flagged(r.getInput().contains("bad"))
                    .categories(java.util.Map.of("hate", true)).scores(java.util.Map.of("hate", 0.9)).build();
        }
        @Override public LlmImageResponse generateImage(LlmImageRequest r) {
            return LlmImageResponse.builder().provider("a").model(r.getModel()).createdAt(java.time.Instant.ofEpochSecond(1700000000L))
                    .images(List.of(new LlmImageResponse.GeneratedImage("http://x/i.png", null, "rev"))).build();
        }
        static volatile LlmEmbeddingRequest last;
        @Override public LlmEmbeddingResponse embed(LlmEmbeddingRequest r) {
            last = r;
            return LlmEmbeddingResponse.builder().provider("a").model(r.getModel())
                    .embeddings(r.getInputs().stream().map(s -> new float[] {1f, 2f}).toList())
                    .usage(LlmUsage.of(4, 0)).build();
        }
    }

    private MockMvc mvc() {
        Rig r = new Rig().build();
        r.registry = new com.llmate.provider.ProviderRegistry(List.of(new EmbAdapter()));
        r.router = new LlmRouter(r.registry, r.props);
        r.gateway = new com.llmate.gateway.LlmGateway(r.router, r.registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), r.props, new RetryPolicy(r.props), RoutingMetrics.none(),
                r.sleeps::add, () -> 0.0);
        return MockMvcBuilders.standaloneSetup(new OpenAiController(r.gateway, r.props))
                .setControllerAdvice(new OpenAiExceptionHandler()).build();
    }

    @Test
    void returnsTheOpenAiListEnvelope() throws Exception {
        mvc().perform(post("/v1/embeddings").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"a/emb\",\"input\":[\"x\",\"y\"],\"encoding_format\":\"float\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.object").value("list"))
                .andExpect(jsonPath("$.data[1].object").value("embedding"))
                .andExpect(jsonPath("$.data[1].index").value(1))
                .andExpect(jsonPath("$.data[0].embedding[1]").value(2.0))
                .andExpect(jsonPath("$.usage.prompt_tokens").value(4))
                .andExpect(jsonPath("$.usage.total_tokens").value(4));
    }

    @Test
    void dimensionsAndUserReachTheAdapter() throws Exception {
        mvc().perform(post("/v1/embeddings").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"a/emb\",\"input\":\"x\",\"dimensions\":256,\"user\":\"u1\"}"))
                .andExpect(status().isOk());
        org.assertj.core.api.Assertions.assertThat(EmbAdapter.last.getDimensions()).isEqualTo(256);
        org.assertj.core.api.Assertions.assertThat(EmbAdapter.last.getUser()).isEqualTo("u1");
    }

    @Test
    void tokenArraysAreDecodedToText() throws Exception {
        // cl100k: 9906 = "Hello", 1917 = " world"
        mvc().perform(post("/v1/embeddings").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"a/emb\",\"input\":[[9906,1917],[9906]]}"))
                .andExpect(status().isOk());
        org.assertj.core.api.Assertions.assertThat(EmbAdapter.last.getInputs()).containsExactly("Hello world", "Hello");
        mvc().perform(post("/v1/embeddings").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"a/emb\",\"input\":[9906,1917]}"))
                .andExpect(status().isOk());
        org.assertj.core.api.Assertions.assertThat(EmbAdapter.last.getInputs()).containsExactly("Hello world");
    }

    @Test
    void base64AndBadInput() throws Exception {
        mvc().perform(post("/v1/embeddings").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"a/emb\",\"input\":\"x\",\"encoding_format\":\"base64\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].embedding").value("AACAPwAAAEA="));
        mvc().perform(post("/v1/embeddings").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"a/emb\",\"input\":[[]]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.param").value("input"));
    }

    @Test
    void moderationsAndImagesUseTheOpenAiShape() throws Exception {
        mvc().perform(post("/v1/moderations").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"a/mod\",\"input\":[\"fine\",\"bad text\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(org.hamcrest.Matchers.startsWith("modr-")))
                .andExpect(jsonPath("$.results[0].flagged").value(false))
                .andExpect(jsonPath("$.results[1].flagged").value(true))
                .andExpect(jsonPath("$.results[1].category_scores.hate").value(0.9))
                .andExpect(jsonPath("$.results[1].category_applied_input_types").doesNotExist());
        mvc().perform(post("/v1/moderations").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"a/omni-moderation-latest\",\"input\":\"bad text\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].category_applied_input_types.hate[0]").value("text"));
        mvc().perform(post("/v1/images/generations").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"a/img\",\"prompt\":\"a cat\",\"n\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(1700000000))
                .andExpect(jsonPath("$.data[0].url").value("http://x/i.png"))
                .andExpect(jsonPath("$.data[0].revised_prompt").value("rev"));
        mvc().perform(post("/v1/images/generations").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.param").value("prompt"));
    }
}
