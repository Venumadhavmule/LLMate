package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.config.LlmateProperties;
import com.llmate.model.LlmUsage;
import com.llmate.provider.ProviderRegistry;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** {@link DeploymentRegistry#remaining}: what is left of every capped window (-1 when not capped). */
class RemainingWindowsTest {

    @Test
    void theInputOutputAndDayWindowsCountDownLikeTheMinuteOnes() {
        var e = new LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("m");
        e.setBaseUrl("http://x");
        e.setApiKey("k");
        e.setItpm(100);
        e.setRpd(5);
        e.setRpm(10);
        var props = new LlmateProperties();
        props.setModelList(new ArrayList<>(List.of(e)));
        var dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()), List.of(
                new com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter.Factory()), () -> 0.0);
        var d = dr.deployments("g").get(0);
        String key = d.id() + "/" + d.model();

        long[] before = dr.remaining(d);
        assertThat(before[DeploymentRegistry.REMAINING_REQUESTS]).isEqualTo(10);
        assertThat(before[DeploymentRegistry.REMAINING_INPUT_TOKENS]).isEqualTo(100);
        assertThat(before[DeploymentRegistry.REMAINING_OUTPUT_TOKENS]).isEqualTo(-1); // not capped
        assertThat(before[DeploymentRegistry.REMAINING_REQUESTS_DAY]).isEqualTo(5);
        assertThat(before[DeploymentRegistry.REMAINING_TOKENS_DAY]).isEqualTo(-1);

        dr.stats().begin(key);
        dr.stats().addUsage(key, LlmUsage.of(30, 7));
        long[] after = dr.remaining(d);
        assertThat(after[DeploymentRegistry.REMAINING_REQUESTS]).isEqualTo(9);
        assertThat(after[DeploymentRegistry.REMAINING_INPUT_TOKENS]).isEqualTo(70);
        assertThat(after[DeploymentRegistry.REMAINING_REQUESTS_DAY]).isEqualTo(4);
    }
}
