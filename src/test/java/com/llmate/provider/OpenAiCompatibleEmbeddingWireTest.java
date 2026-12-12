package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.model.LlmCapability;
import com.llmate.model.LlmEmbeddingRequest;
import com.llmate.model.LlmEmbeddingResponse;
import com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** {@code embed()} on an openai-compatible deployment posts to {@code /embeddings} and maps the vectors back. */
class OpenAiCompatibleEmbeddingWireTest {

    private static final String ANSWER = """
        {"object":"list","model":"emb-x","data":[
           {"object":"embedding","index":0,"embedding":[0.5,0.25]},
           {"object":"embedding","index":1,"embedding":[-1.0,2.0]}],
         "usage":{"prompt_tokens":7,"total_tokens":7}}""";

    @Test
    void embeddingsGoToTheEmbeddingsEndpointAndVectorsComeBack() throws Exception {
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            path.set(ex.getRequestURI().getPath());
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = ANSWER.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            String url = "http://127.0.0.1:" + srv.getAddress().getPort();
            var adapter = new GenericOpenAiCompatibleAdapter(Deployment.builder("d1", "g", "openai-compatible", "emb-x")
                    .apiKey("k").baseUrl(url).build());
            assertThat(adapter.supports(LlmCapability.EMBEDDINGS)).isTrue();

            LlmEmbeddingResponse r = adapter.embed(LlmEmbeddingRequest.of("d1", "emb-x", List.of("alpha", "beta")));

            assertThat(path.get()).endsWith("/embeddings");
            assertThat(body.get()).contains("\"alpha\"").contains("\"beta\"").contains("emb-x");
            assertThat(r.getEmbeddings()).hasSize(2);
            assertThat(r.getEmbeddings().get(0)).containsExactly(0.5f, 0.25f);
            assertThat(r.getEmbeddings().get(1)).containsExactly(-1.0f, 2.0f);
            assertThat(r.getUsage().getPromptTokens()).isEqualTo(7);
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void azureImagesUseTheDeploymentPathAndApiVersion() throws Exception {
        AtomicReference<String> uri = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            uri.set(ex.getRequestURI().toString());
            ex.getRequestBody().readAllBytes();
            byte[] out = """
                {"created":1,"data":[{"url":"http://img/1.png"}]}""".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            String url = "http://127.0.0.1:" + srv.getAddress().getPort();
            var azure = (GenericOpenAiCompatibleAdapter) new GenericOpenAiCompatibleAdapter.AzureFactory().create(
                    Deployment.builder("az", "g", "azure-openai", "my-img").apiKey("k").baseUrl(url)
                            .options(java.util.Map.of(Deployment.API_VERSION, "2024-10-21")).build());
            assertThat(azure.supports(LlmCapability.IMAGE_GENERATION)).isTrue();
            var r = azure.generateImage(com.llmate.model.LlmImageRequest.of("az", "my-img", "a cat"));
            assertThat(r.getImages()).hasSize(1);
            assertThat(r.getImages().get(0).getUrl()).isEqualTo("http://img/1.png");
            assertThat(uri.get()).as(uri.get()).contains("/openai/deployments/my-img/images/generations")
                    .contains("api-version=2024-10-21");
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void openAiCompatibleServersDoNotAdvertiseImages() {
        var generic = new GenericOpenAiCompatibleAdapter(Deployment.builder("d1", "g", "openai-compatible", "m")
                .apiKey("k").baseUrl("http://127.0.0.1:1").build());
        assertThat(generic.supports(LlmCapability.IMAGE_GENERATION)).isFalse();
    }

    @Test
    void azureEmbeddingsUseTheDeploymentPathAndApiVersion() throws Exception {
        AtomicReference<String> uri = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            uri.set(ex.getRequestURI().toString());
            ex.getRequestBody().readAllBytes();
            byte[] out = ANSWER.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            String url = "http://127.0.0.1:" + srv.getAddress().getPort();
            var azure = (GenericOpenAiCompatibleAdapter) new GenericOpenAiCompatibleAdapter.AzureFactory().create(
                    Deployment.builder("az", "g", "azure-openai", "my-emb").apiKey("k").baseUrl(url)
                            .options(java.util.Map.of(Deployment.API_VERSION, "2024-10-21")).build());
            assertThat(azure.supports(LlmCapability.EMBEDDINGS)).isTrue();
            LlmEmbeddingResponse r = azure.embed(LlmEmbeddingRequest.of("az", "my-emb", List.of("alpha")));
            assertThat(r.getEmbeddings()).hasSize(2);
            assertThat(uri.get()).as(uri.get()).contains("/openai/deployments/my-emb/embeddings")
                    .contains("api-version=2024-10-21");
        } finally {
            srv.stop(0);
        }
    }
}
