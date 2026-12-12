package com.llmate.routing;

import com.llmate.exception.LlmException;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.MessageRole;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** LiteLLM {@code validate_chat_completion_tool_choice} and {@code drops_unsupported_allowed_tools_tool_choice}. */
class ToolChoicesTest {

    private static final Map<String, Object> CHAT_ALLOWED = Map.of("type", "allowed_tools",
            "allowed_tools", Map.of("mode", "required", "tools", List.of(Map.of("type", "function", "function", Map.of("name", "f")))));

    @Test
    void choicesAreNormalisedLikeLiteLlm() {
        assertThat(ToolChoices.normalize("auto")).isEqualTo("auto");
        assertThat(ToolChoices.normalize(Map.of("type", "required"))).isEqualTo("required");
        var fn = Map.of("type", "function", "function", Map.of("name", "f"));
        assertThat(ToolChoices.normalize(fn)).isSameAs(fn);
        var hosted = Map.of("type", "web_search_preview");
        assertThat(ToolChoices.normalize(hosted)).isSameAs(hosted);
        assertThat(ToolChoices.normalize(CHAT_ALLOWED)).isEqualTo(CHAT_ALLOWED);
        // Responses layout, function named at the top level: rewritten to the chat layout
        assertThat(ToolChoices.normalize(Map.of("type", "allowed_tools", "mode", "required",
                "tools", List.of(Map.of("type", "function", "name", "f"))))).isEqualTo(CHAT_ALLOWED);

        assertThatThrownBy(() -> ToolChoices.normalize(Map.of("type", "function"))).hasMessageContaining("follows the OpenAI spec");
        assertThatThrownBy(() -> ToolChoices.normalize(Map.of("function", Map.of("name", "f")))).hasMessageContaining("OpenAI spec");
        assertThatThrownBy(() -> ToolChoices.normalize(Map.of("type", "allowed_tools", "mode", "sometimes",
                "tools", List.of(Map.of("type", "function", "name", "f"))))).hasMessageContaining(ToolChoices.CHAT_LAYOUT);
        assertThatThrownBy(() -> ToolChoices.normalize(Map.of("type", "allowed_tools", "mode", "auto", "tools", List.of())))
                .hasMessageContaining("allowed_tools tool_choice must be");
        assertThatThrownBy(() -> ToolChoices.normalize(42)).hasMessageContaining("Expecting str, or dict");
    }

    private static LlmChatRequest withAllowedTools(String provider, String model) {
        return LlmChatRequest.builder().provider(provider).model(model)
                .message(new LlmMessage(MessageRole.USER, "hi", null, null, null))
                .tools(List.of(Map.of("type", "function", "function", Map.of("name", "f"))))
                .toolChoice(CHAT_ALLOWED).build();
    }

    @Test
    void allowedToolsChoiceGoesToOpenAiOnly() {
        FakeAdapter openai = new FakeAdapter("openai").thenOk("ok");
        Rig rig = new Rig().build(openai);
        rig.gateway.chat(withAllowedTools("openai", "gpt-4o"));
        assertThat(openai.calls.get(0).getToolChoice()).isEqualTo(CHAT_ALLOWED);

        FakeAdapter anthropic = new FakeAdapter("anthropic").thenOk("never");
        Rig refused = new Rig().build(anthropic);
        assertThatThrownBy(() -> refused.gateway.chat(withAllowedTools("anthropic", "claude-sonnet-4-5")))
                .isInstanceOf(LlmException.class).hasMessageContaining("'allowed_tools' is only supported for");
        assertThat(anthropic.calls).isEmpty();

        FakeAdapter dropped = new FakeAdapter("anthropic").thenOk("ok");
        Rig drop = new Rig().configure(p -> p.getRouting().setDropParams(true)).build(dropped);
        drop.gateway.chat(withAllowedTools("anthropic", "claude-sonnet-4-5"));
        assertThat(dropped.calls.get(0).getToolChoice()).isNull();
        assertThat(dropped.calls.get(0).getTools()).hasSize(1);
    }

    @Test
    void customToolsGoToWireDeploymentsOnly() {
        var custom = Map.<String, Object>of("type", "custom", "custom", Map.of("name", "grammar"));
        var fn = Map.<String, Object>of("type", "function", "function", Map.of("name", "f"));
        var choice = Map.of("type", "custom", "custom", Map.of("name", "grammar"));
        assertThat(ToolChoices.normalize(choice)).isSameAs(choice);

        FakeAdapter openai = new FakeAdapter("openai").thenOk("never");
        Rig refused = new Rig().build(openai);
        var req = LlmChatRequest.builder().provider("openai").model("gpt-4o")
                .message(new LlmMessage(MessageRole.USER, "hi", null, null, null)).tools(List.of(custom, fn)).toolChoice(choice).build();
        assertThatThrownBy(() -> refused.gateway.chat(req)).isInstanceOf(LlmException.class)
                .hasMessageContaining("custom tools are only sent to");
        assertThat(openai.calls).isEmpty();

        FakeAdapter dropped = new FakeAdapter("openai").thenOk("ok");
        Rig drop = new Rig().configure(p -> p.getRouting().setDropParams(true)).build(dropped);
        drop.gateway.chat(LlmChatRequest.builder().provider("openai").model("gpt-4o")
                .message(new LlmMessage(MessageRole.USER, "hi", null, null, null)).tools(List.of(custom, fn)).toolChoice(choice).build());
        assertThat(dropped.calls.get(0).getTools()).containsExactly(fn);
        assertThat(dropped.calls.get(0).getToolChoice()).isNull();

        // a wire deployment gets them as received
        var props = new com.llmate.config.LlmateProperties();
        var e = new com.llmate.config.LlmateProperties.ModelEntry();
        e.setName("g");
        e.setProvider("openai-passthrough");
        e.setModel("m");
        e.setBaseUrl("http://x");
        props.setModelList(new java.util.ArrayList<>(List.of(e)));
        Map<String, FakeAdapter> made = new java.util.HashMap<>();
        var factory = new com.llmate.provider.ProviderClientFactory() {
            @Override
            public String providerType() {
                return "openai-passthrough";
            }

            @Override
            public com.llmate.provider.LlmProviderAdapter create(Deployment d) {
                return made.computeIfAbsent(d.id(), id -> new FakeAdapter(id).thenOk("ok"));
            }
        };
        var registry = new com.llmate.provider.ProviderRegistry(List.of());
        var router = new LlmRouter(registry, props, new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0));
        var gw = new com.llmate.gateway.LlmGateway(router, registry, List.of(), new com.llmate.memory.LlmChatMemoryService(),
                props, new RetryPolicy(props), RoutingMetrics.none(), d -> { }, () -> 0.0);
        gw.chat(LlmChatRequest.builder().model("g").message(new LlmMessage(MessageRole.USER, "hi", null, null, null))
                .tools(List.of(custom, fn)).toolChoice(choice).build());
        var sent = made.values().iterator().next().calls.get(0);
        assertThat(sent.getTools()).containsExactly(custom, fn);
        assertThat(sent.getToolChoice()).isEqualTo(choice);
    }
}
