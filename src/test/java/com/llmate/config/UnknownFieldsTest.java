package com.llmate.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class UnknownFieldsTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Cfg.class);

    @EnableConfigurationProperties(LlmateProperties.class)
    static class Cfg { }

    @Test
    void aMisspelledDeploymentFieldStopsStartup() {
        runner.withPropertyValues("llmate.model-list[0].name=g", "llmate.model-list[0].rpmm=5")
                .run(ctx -> assertThat(ctx.getStartupFailure()).hasCauseInstanceOf(BindException.class)
                        .hasStackTraceContaining("rpmm"));
    }

    @Test
    void knownFieldsStillBind() {
        runner.withPropertyValues("llmate.model-list[0].name=g", "llmate.model-list[0].rpm=5")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }
}
