package com.llmate.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Binds the keys of the worked example in docs/litellm-config-equivalent.md. A misspelled key stops startup
 * (see UnknownFieldsTest), so this keeps the document honest.
 */
class LitellmConfigEquivalentTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Cfg.class)
            .withPropertyValues(
                    "llmate.model-list[0].name=gpt-4o",
                    "llmate.model-list[0].id=openai-gpt4o-eu",
                    "llmate.model-list[0].provider=openai",
                    "llmate.model-list[0].model=gpt-4o",
                    "llmate.model-list[0].api-key=k1",
                    "llmate.model-list[0].rpm=500",
                    "llmate.model-list[0].tpm=300000",
                    "llmate.model-list[0].order=1",
                    "llmate.model-list[1].name=gpt-4o",
                    "llmate.model-list[1].provider=azure",
                    "llmate.model-list[1].model=gpt-4o-deployment",
                    "llmate.model-list[1].base-url=https://my-azure.openai.azure.com",
                    "llmate.model-list[1].api-key=k2",
                    "llmate.model-list[1].order=2",
                    "llmate.model-list[1].timeout=30s",
                    "llmate.model-list[2].name=claude",
                    "llmate.model-list[2].provider=anthropic",
                    "llmate.model-list[2].model=claude-3-5-sonnet-20241022",
                    "llmate.model-list[2].api-key=k3",
                    "llmate.model-list[2].max-parallel-requests=8",
                    "llmate.routing.strategy=least-busy",
                    "llmate.routing.retry.num-retries=2",
                    "llmate.routing.cooldown.enabled=true",
                    "llmate.routing.cooldown.allowed-fails=3",
                    "llmate.routing.cooldown.time=30s",
                    "llmate.routing.timeout=60s",
                    "llmate.routing.drop-params=true",
                    "llmate.routing.fallbacks[0]=claude");

    @EnableConfigurationProperties(LlmateProperties.class)
    static class Cfg { }

    @Test
    void theWorkedExampleBindsAndKeepsItsValues() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            LlmateProperties p = ctx.getBean(LlmateProperties.class);
            assertThat(p.getModelList()).hasSize(3);
            assertThat(p.getModelList().get(0).getId()).isEqualTo("openai-gpt4o-eu");
            assertThat(p.getModelList().get(1).getMaxParallelRequests()).isZero();
            assertThat(p.getModelList().get(2).getMaxParallelRequests()).isEqualTo(8);
            assertThat(p.getRouting().getStrategy()).isEqualTo("least-busy");
            assertThat(p.getRouting().getRetry().getNumRetries()).isEqualTo(2);
            assertThat(p.getRouting().getCooldown().getAllowedFails()).isEqualTo(3);
            assertThat(p.getRouting().isDropParams()).isTrue();
            assertThat(p.getRouting().getFallbacks()).containsExactly("claude");
        });
    }
}
