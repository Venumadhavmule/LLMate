package com.llmate.routing;

import com.llmate.cache.CacheKeys;
import com.llmate.config.LlmateProperties;
import com.llmate.controller.LlmController;
import com.llmate.dto.ChatRequestDto;
import com.llmate.model.LlmChatRequest;
import com.llmate.provider.ProviderRegistry;
import com.llmate.routing.RouterTestSupport.FakeAdapter;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Client headers forwarded to the provider for the model groups listed in forward-client-headers. */
class ClientHeadersTest {

    private static LlmateProperties.ModelEntry entry(String name, String model) {
        LlmateProperties.ModelEntry e = new LlmateProperties.ModelEntry();
        e.setName(name);
        e.setModel(model);
        e.setBaseUrl("http://x");
        e.setWeight(1.0);
        return e;
    }

    private static Map<String, String> headers(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    void onlyTheForwardableHeadersAreKept() {
        Map<String, String> f = ClientHeaders.forwardable(headers(
                "X-Request-Id", "abc", "x-stainless-os", "linux", "x-llmate-tenant", "t",
                "Authorization", "Bearer s", "anthropic-beta", "tools-2024", "Content-Type", "application/json"));
        assertThat(f).containsExactlyInAnyOrderEntriesOf(Map.of("x-request-id", "abc", "anthropic-beta", "tools-2024"));
    }

    @Test
    void theControllerStoresTheForwardableHeadersInTheOptions() {
        ChatRequestDto body = new ChatRequestDto();
        body.setModel("g");
        LlmController.applyClientHeaders(body, headers("x-trace", "1", "authorization", "secret"));
        assertThat(body.getProviderOptions()).containsEntry(ClientHeaders.OPTION, Map.of("x-trace", "1"));

        ChatRequestDto explicit = new ChatRequestDto();
        explicit.setModel("g");
        explicit.setProviderOptions(Map.of(ClientHeaders.OPTION, Map.of("x-mine", "2")));
        LlmController.applyClientHeaders(explicit, headers("x-trace", "1"));
        assertThat(explicit.getProviderOptions().get(ClientHeaders.OPTION)).isEqualTo(Map.of("x-mine", "2"));
    }

    @Test
    void aGroupListedInTheSettingGetsTheHeadersAndOthersDoNot() {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setForwardClientHeaders(List.of("Chat-Group"));
        props.setModelList(new ArrayList<>(List.of(entry("chat-group", "m1"), entry("other", "m2"))));
        ProviderRegistry registry = new ProviderRegistry(List.of());
        ParityPhaseATest.FakeFactory factory = new ParityPhaseATest.FakeFactory();
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        LlmRouter router = new LlmRouter(registry, props, dr);
        var gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props),
                RoutingMetrics.none(), d -> { }, () -> 0.0);
        factory.made.get("chat-group-1").thenOk("x");
        factory.made.get("other-1").thenOk("y");

        LlmChatRequest listed = RouterTestSupport.request(null, "chat-group");
        listed.setProviderOptions(Map.of(ClientHeaders.OPTION, Map.of("x-trace", "1", "anthropic-beta", "b")));
        gateway.chat(listed);
        LlmChatRequest sent = factory.made.get("chat-group-1").calls.get(0);
        assertThat(sent.getProviderOptions()).doesNotContainKey(ClientHeaders.OPTION);
        assertThat(sent.getProviderOptions().get("http_headers"))
                .isEqualTo(Map.of("x-trace", "1", "anthropic-beta", "b"));

        LlmChatRequest other = RouterTestSupport.request(null, "other");
        other.setProviderOptions(Map.of(ClientHeaders.OPTION, Map.of("x-trace", "1")));
        gateway.chat(other);
        LlmChatRequest notSent = factory.made.get("other-1").calls.get(0);
        assertThat(notSent.getProviderOptions()).doesNotContainKey(ClientHeaders.OPTION)
                .doesNotContainKey("http_headers");
    }

    @Test
    void theHeadersDoNotChangeTheCacheKey() {
        LlmChatRequest plain = RouterTestSupport.request(null, "g");
        LlmChatRequest withHeaders = RouterTestSupport.request(null, "g");
        withHeaders.setProviderOptions(Map.of(ClientHeaders.OPTION, Map.of("x-trace", "1")));
        assertThat(CacheKeys.chatKey(withHeaders, "ns")).isEqualTo(CacheKeys.chatKey(plain, "ns"));
    }
}
