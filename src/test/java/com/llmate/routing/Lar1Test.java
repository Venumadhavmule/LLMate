package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.llmate.config.LlmateProperties;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.MessageRole;
import com.llmate.provider.ProviderRegistry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** LAR-1 routing: mirrors LiteLLM's {@code _classify_request} table and the exact-type / fallback selection. */
class Lar1Test {

    private static LlmateProperties.RoutingConfig cfg() {
        var r = new LlmateProperties().getRouting();
        r.setLar1(true);
        return r;
    }

    @Test
    void confidenceTable() {
        var r = cfg();
        assertThat(Lar1.classify(Map.of("confidence", 0.1), r)).isEqualTo("cloud-smart");
        assertThat(Lar1.classify(Map.of("confidence", 0.3), r)).isEqualTo("cloud-fast");
        assertThat(Lar1.classify(Map.of("confidence", 0.49), r)).isEqualTo("cloud-fast");
        assertThat(Lar1.classify(Map.of("confidence", 0.5), r)).isEqualTo("local");
        assertThat(Lar1.classify(Map.of("confidence", 0.7), r)).isEqualTo("deep");
        assertThat(Lar1.classify(Map.of("confidence", 1.0), r)).isEqualTo("deep");
    }

    @Test
    void evidenceAndTimeOverrideConfidence() {
        var r = cfg();
        assertThat(Lar1.classify(Map.of("confidence", 0.95, "evidence", List.of("UNVERIFIED")), r)).isEqualTo("cloud-smart");
        assertThat(Lar1.classify(Map.of("confidence", 0.95, "time", "MEM"), r)).isEqualTo("cloud-fast");
        // UNVERIFIED wins over MEM
        assertThat(Lar1.classify(Map.of("evidence", List.of("UNVERIFIED"), "time", "MEM"), r)).isEqualTo("cloud-smart");
    }

    @Test
    void missingOrInvalidMetadataIsTheDefaultConfidence() {
        var r = cfg();
        assertThat(Lar1.classify(null, r)).isEqualTo("local");
        assertThat(Lar1.classify("garbage", r)).isEqualTo("local");
        assertThat(Lar1.classify(Map.of("confidence", 7), r)).isEqualTo("local");
        assertThat(Lar1.classify(Map.of("confidence", "high"), r)).isEqualTo("local");
    }

    @Test
    void thresholdsAreConfigurableAndMustBeOrdered() {
        var r = cfg();
        r.setLar1ConfidenceThresholdLow(0.1);
        r.setLar1ConfidenceThresholdMedium(0.2);
        r.setLar1ConfidenceThresholdHigh(0.3);
        assertThat(Lar1.classify(Map.of("confidence", 0.25), r)).isEqualTo("local");
        r.setLar1ConfidenceThresholdMedium(0.05);
        assertThatThrownBy(() -> Lar1.checkThresholds(r)).hasMessageContaining("0 < low < medium < high < 1");
    }

    private static LlmateProperties.ModelEntry entry(String model, String type) {
        var e = new LlmateProperties.ModelEntry();
        e.setName("agent");
        e.setModel(model);
        e.setBaseUrl("http://x");
        e.setTags(type == null ? java.util.Set.of() : java.util.Set.of("lar1:" + type));
        return e;
    }

    private static LlmRouter router(boolean on, List<LlmateProperties.ModelEntry> entries) {
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setLar1(on);
        props.setModelList(new java.util.ArrayList<>(entries));
        DeploymentRegistry dr = new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.9);
        return new LlmRouter(new ProviderRegistry(List.of()), props, dr);
    }

    private static LlmChatRequest req(Object lar1) {
        var b = LlmChatRequest.builder().model("agent").messages(List.of(new LlmMessage(MessageRole.USER, "q")));
        if (lar1 != null) {
            b.providerOptions(Map.of("lar1", lar1));
        }
        return b.build();
    }

    @Test
    void theRequestGoesToTheDeploymentOfItsType() {
        var r = router(true, List.of(entry("m-smart", "cloud-smart"), entry("m-local", "local"), entry("m-deep", "deep")));
        assertThat(r.resolve(req(Map.of("confidence", 0.1))).describe()).endsWith("m-smart");
        assertThat(r.resolve(req(Map.of("confidence", 0.6))).describe()).endsWith("m-local");
        assertThat(r.resolve(req(Map.of("confidence", 0.9))).describe()).endsWith("m-deep");
        assertThat(r.resolve(req(null)).describe()).endsWith("m-local");
    }

    @Test
    void noDeploymentOfTheTypeFallsBackToTheGroup() {
        var r = router(true, List.of(entry("m-smart", "cloud-smart"), entry("m-local", "local")));
        assertThat(r.resolve(req(Map.of("confidence", 0.9))).describe()).isNotBlank();
    }

    @Test
    void offByDefaultTheMetadataIsIgnored() {
        var r = router(false, List.of(entry("m-smart", "cloud-smart"), entry("m-local", "local")));
        // random 0.9 of two equal weights: the second deployment, whatever the confidence
        assertThat(r.resolve(req(Map.of("confidence", 0.1))).describe()).endsWith("m-local");
    }
}
