package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.config.LlmateProperties;
import com.llmate.model.LlmChatRequest;
import com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter;
import com.llmate.routing.Deployment;
import com.llmate.routing.DeploymentRegistry;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** {@code organization} and {@code api-version} of a model-list entry reach the upstream request. */
class DeploymentOptionsWireTest {

    private static final String ANSWER = """
        {"id":"x","object":"chat.completion","model":"m","choices":[{"index":0,"finish_reason":"stop",
         "message":{"role":"assistant","content":"ok"}}],
         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""";

    private record Seen(String uri, Map<String, List<String>> headers) { }

    private Seen call(String model, java.util.function.Function<String, GenericOpenAiCompatibleAdapter> adapterOf) throws Exception {
        return call(model, adapterOf, LlmChatRequest.builder().model(model).userMessage("hi").build());
    }

    private Seen call(String model, java.util.function.Function<String, GenericOpenAiCompatibleAdapter> adapterOf,
            LlmChatRequest request) throws Exception {
        AtomicReference<Seen> seen = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            Map<String, List<String>> h = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            h.putAll(ex.getRequestHeaders());
            seen.set(new Seen(ex.getRequestURI().toString(), h));
            ex.getRequestBody().readAllBytes();
            byte[] out = ANSWER.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            adapterOf.apply("http://127.0.0.1:" + srv.getAddress().getPort())
                    .chat(request);
            return seen.get();
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void organizationIsSentAsAHeader() throws Exception {
        Seen s = call("gpt-x", url -> new GenericOpenAiCompatibleAdapter(Deployment.builder("d1", "g", "openai-compatible", "gpt-x")
                .apiKey("k").baseUrl(url).options(Map.of(Deployment.ORGANIZATION, "org-42")).build()));
        assertThat(s.headers().get("OpenAI-Organization")).containsExactly("org-42");
    }

    @Test
    void httpHeadersOptionReachesTheUpstream() throws Exception {
        Seen s = call("gpt-x", url -> {
            var a = new GenericOpenAiCompatibleAdapter(Deployment.builder("d1", "g", "openai-compatible", "gpt-x")
                    .apiKey("k").baseUrl(url).build());
            return a;
        }, LlmChatRequest.builder().model("gpt-x").userMessage("hi")
                .providerOptions(Map.of("http_headers", Map.of("x-session-affinity", "s-7"))).build());
        assertThat(s.headers().get("x-session-affinity")).containsExactly("s-7");
    }

    @Test
    void azureDeploymentSendsTheApiVersionAndTheDeploymentName() throws Exception {
        Seen s = call("my-gpt", url -> (GenericOpenAiCompatibleAdapter) new GenericOpenAiCompatibleAdapter.AzureFactory().create(
                Deployment.builder("d1", "g", "azure-openai", "my-gpt")
                        .apiKey("k").baseUrl(url).options(Map.of(Deployment.API_VERSION, "2024-10-21")).build()));
        assertThat(s.uri()).as(s.uri()).contains("api-version=2024-10-21").contains("my-gpt");
    }

    @Test
    void modelListEntryFieldsBecomeDeploymentOptions() {
        LlmateProperties props = new LlmateProperties();
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName("az");
        e.setProvider("azure-openai");
        e.setModel("my-gpt");
        e.setBaseUrl("http://127.0.0.1:1");
        e.setApiVersion("2024-10-21");
        e.setApiKey("k");
        e.setOrganization("org-1");
        props.setModelList(new java.util.ArrayList<>(List.of(e)));
        DeploymentRegistry dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new GenericOpenAiCompatibleAdapter.AzureFactory()), () -> 0.5);
        Deployment d = dr.deployments("az").get(0);
        assertThat(d.options()).containsEntry("api-version", "2024-10-21").containsEntry("organization", "org-1");
    }
}
