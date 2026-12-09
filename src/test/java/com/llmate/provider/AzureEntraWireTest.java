package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.llmate.model.LlmCapability;
import com.llmate.model.LlmChatRequest;
import com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter;
import com.llmate.routing.Deployment;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Azure Entra ID: bearer token from a client-credentials grant (or static), sent instead of {@code api-key}. */
class AzureEntraWireTest {

    private static final String CHAT = """
        {"id":"x","object":"chat.completion","model":"m","choices":[{"index":0,"finish_reason":"stop",
         "message":{"role":"assistant","content":"ok"}}],
         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""";

    /** Fake login authority ({@code /{tenant}/oauth2/v2.0/token}) and fake Azure endpoint, both on one server. */
    private static final class Fake implements AutoCloseable {
        final HttpServer srv;
        final AtomicInteger tokenCalls = new AtomicInteger();
        final AtomicReference<String> tokenForm = new AtomicReference<>();
        final AtomicReference<String> auth = new AtomicReference<>();
        final AtomicReference<String> apiKey = new AtomicReference<>();
        final AtomicReference<String> chatUri = new AtomicReference<>();
        volatile int tokenStatus = 200;
        volatile String token = "tok-1";
        volatile int expiresIn = 3600;

        Fake() throws Exception {
            srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            srv.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                byte[] body = ex.getRequestBody().readAllBytes();
                String out;
                if (path.endsWith("/oauth2/v2.0/token")) {
                    tokenCalls.incrementAndGet();
                    tokenForm.set(new String(body, StandardCharsets.UTF_8));
                    out = tokenStatus == 200
                        ? "{\"token_type\":\"Bearer\",\"expires_in\":" + expiresIn + ",\"access_token\":\"" + token + "\"}"
                        : "{\"error\":\"invalid_client\"}";
                    respond(ex, tokenStatus, out);
                    return;
                }
                auth.set(ex.getRequestHeaders().getFirst("Authorization"));
                apiKey.set(ex.getRequestHeaders().getFirst("api-key"));
                chatUri.set(ex.getRequestURI().toString());
                respond(ex, 200, CHAT);
            });
            srv.start();
        }

        String url() {
            return "http://127.0.0.1:" + srv.getAddress().getPort();
        }

        @Override
        public void close() {
            srv.stop(0);
        }

        private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String out) throws java.io.IOException {
            byte[] b = out.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        }
    }

    private static GenericOpenAiCompatibleAdapter azure(Fake f, Map<String, String> extra) {
        Map<String, String> opts = new java.util.HashMap<>(Map.of(Deployment.API_VERSION, "2024-10-21"));
        opts.putAll(extra);
        return (GenericOpenAiCompatibleAdapter) new GenericOpenAiCompatibleAdapter.AzureFactory().create(
                Deployment.builder("az", "g", "azure-openai", "my-gpt").baseUrl(f.url()).options(opts).build());
    }

    private static Map<String, String> clientCredentials(Fake f) {
        return Map.of(Deployment.AZURE_AD_TENANT_ID, "t1", Deployment.AZURE_AD_CLIENT_ID, "cid",
            Deployment.AZURE_AD_CLIENT_SECRET, "sec", Deployment.AZURE_AD_LOGIN_URL, f.url());
    }

    private static LlmChatRequest hi() {
        return LlmChatRequest.builder().model("my-gpt").userMessage("hi").build();
    }

    @Test
    void clientCredentialsTokenIsSentAsBearerAndNoApiKey() throws Exception {
        try (Fake f = new Fake()) {
            var a = azure(f, clientCredentials(f));
            assertThat(a.supports(LlmCapability.CHAT)).isTrue();
            a.chat(hi());
            assertThat(f.auth.get()).isEqualTo("Bearer tok-1");
            assertThat(f.apiKey.get()).isNull();
            assertThat(f.tokenForm.get()).contains("grant_type=client_credentials")
                .contains("client_id=cid").contains("client_secret=sec")
                .contains("scope=https%3A%2F%2Fcognitiveservices.azure.com%2F.default");
            assertThat(f.chatUri.get()).contains("/openai/deployments/my-gpt/chat/completions");
        }
    }

    @Test
    void tokenIsCachedAcrossCallsAndSharedByTheDeployment() throws Exception {
        try (Fake f = new Fake()) {
            var a = azure(f, clientCredentials(f));
            a.chat(hi());
            a.chat(hi());
            assertThat(f.tokenCalls.get()).isEqualTo(1);
            assertThat(f.auth.get()).isEqualTo("Bearer tok-1");
        }
    }

    @Test
    void tokenNearExpiryIsRefreshedBeforeTheCall() throws Exception {
        try (Fake f = new Fake()) {
            f.expiresIn = 60; // inside the five-minute margin: never cached
            var a = azure(f, clientCredentials(f));
            a.chat(hi());
            int after = f.tokenCalls.get();
            f.token = "tok-2";
            a.chat(hi());
            assertThat(f.tokenCalls.get()).as("no cache inside the margin").isGreaterThan(after);
            assertThat(f.auth.get()).isEqualTo("Bearer tok-2");
        }
    }

    @Test
    void staticTokenIsSentWithoutAnyLoginCall() throws Exception {
        try (Fake f = new Fake()) {
            var a = azure(f, Map.of(Deployment.AZURE_AD_TOKEN, "static-9"));
            a.chat(hi());
            assertThat(f.auth.get()).isEqualTo("Bearer static-9");
            assertThat(f.tokenCalls.get()).isZero();
        }
    }

    @Test
    void failedTokenRequestIsAnAuthError() throws Exception {
        try (Fake f = new Fake()) {
            f.tokenStatus = 401;
            var a = azure(f, clientCredentials(f));
            assertThatThrownBy(() -> a.chat(hi())).isInstanceOf(com.llmate.exception.LlmException.class);
            assertThat(f.auth.get()).isNull();
            assertThat(a.isAvailable()).isFalse();
        }
    }

    @Test
    void modelListFieldsBecomeDeploymentOptions() {
        var props = new com.llmate.config.LlmateProperties();
        var e = new com.llmate.config.LlmateProperties.ModelEntry();
        e.setName("az");
        e.setProvider("azure-openai");
        e.setModel("my-gpt");
        e.setBaseUrl("http://127.0.0.1:1");
        var ad = new com.llmate.config.LlmateProperties.AzureAd();
        ad.setTenantId("t1");
        ad.setClientId("cid");
        ad.setClientSecret("sec");
        e.setAzureAd(ad);
        props.setModelList(new java.util.ArrayList<>(List.of(e)));
        var dr = new com.llmate.routing.DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new GenericOpenAiCompatibleAdapter.AzureFactory()), () -> 0.5);
        Deployment d = dr.deployments("az").get(0);
        assertThat(d.options()).containsEntry(Deployment.AZURE_AD_TENANT_ID, "t1")
            .containsEntry(Deployment.AZURE_AD_CLIENT_SECRET, "sec");
        assertThat(d.apiKey()).isNull();
    }
}
