package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.provider.ProviderRegistry;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static com.llmate.routing.RouterTestSupport.request;

/** A group whose every deployment is too small for the prompt fails with one error naming each of them. */
class ContextWindowGroupErrorTest {

    private static LlmateProperties.ModelEntry entry(String name, int window) {
        var e = new LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel(name);
        e.setApiKey("k");
        e.setBaseUrl("http://x");
        e.setMaxInputTokens(window);
        return e;
    }

    @Test
    void everyDeploymentRefusedByItsWindowGivesOneErrorListingEach() {
        LlmateProperties props = new LlmateProperties();
        props.setModelList(new ArrayList<>(List.of(entry("small-a", 1), entry("small-b", 1))));
        var factory = new ParityPhaseATest.FakeFactory();
        ProviderRegistry registry = new ProviderRegistry(List.of());
        DeploymentRegistry dr = new DeploymentRegistry(props, registry, List.of(factory), () -> 0.0);
        LlmRouter router = new LlmRouter(registry, props, dr);
        var gateway = new com.llmate.gateway.LlmGateway(router, registry, List.of(),
                new com.llmate.memory.LlmChatMemoryService(), props, new RetryPolicy(props),
                RoutingMetrics.none(), d -> { }, () -> 0.0);
        var longPrompt = request(null, "g");
        longPrompt.setMessages(List.of(com.llmate.model.LlmMessage.user("hello ".repeat(200))));

        assertThatThrownBy(() -> gateway.chat(longPrompt)).isInstanceOf(LlmException.class)
                .satisfies(ex -> {
                    LlmException le = (LlmException) ex;
                    assertThat(le.failureKind()).isEqualTo(LlmFailureKind.CONTEXT_WINDOW_EXCEEDED);
                    assertThat(le.getMessage()).contains("no deployment of g fits the prompt")
                            .contains("g-1/").contains("g-2/");
                });
        assertThat(factory.made.values()).allSatisfy(a -> assertThat(a.calls).isEmpty()); // none was called
    }
}
