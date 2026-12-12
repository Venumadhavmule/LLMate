package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.config.LlmateProperties;
import com.llmate.provider.ProviderRegistry;
import com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The catalogue's {@code assistantPrefill} flag decides a prefix when the deployment does not say. */
class AssistantPrefillCatalogTest {

    @TempDir
    Path dir;

    private DeploymentRegistry registry(String overlay, String... entries) throws Exception {
        Path file = dir.resolve("catalog.json");
        Files.writeString(file, overlay);
        LlmateProperties props = new LlmateProperties();
        props.getRouting().setModelCatalogFile(file.toString());
        List<LlmateProperties.ModelEntry> list = new ArrayList<>();
        for (String spec : entries) {
            String[] p = spec.split("\\|", 3); // name|model|explicit-flag-or-empty
            var e = new LlmateProperties.ModelEntry();
            e.setName(p[0]);
            e.setModel(p[1]);
            e.setApiKey("k");
            e.setBaseUrl("http://x");
            if (!p[2].isEmpty()) {
                e.setSupportsAssistantPrefill(Boolean.valueOf(p[2]));
            }
            list.add(e);
        }
        props.setModelList(list);
        return new DeploymentRegistry(props, new ProviderRegistry(List.of()),
                List.of(new GenericOpenAiCompatibleAdapter.Factory()), () -> 0.0);
    }

    @Test
    void catalogueFalseRefusesAPrefixUnlessTheDeploymentSaysTrue() throws Exception {
        String overlay = "{\"openai-compatible/no-prefill\":{\"in\":1000,\"assistantPrefill\":false}}";
        DeploymentRegistry dr = registry(overlay,
                "g|no-prefill|", // catalogue says no
                "h|no-prefill|true", // the deployment overrides it
                "k|other-model|"); // not in the catalogue: allowed
        assertThat(dr.canTakeAssistantPrefill("g-1")).isFalse();
        assertThat(dr.canTakeAssistantPrefill("h-1")).isTrue();
        assertThat(dr.canTakeAssistantPrefill("k-1")).isTrue();
        assertThat(dr.canTakeAssistantPrefill("unknown-provider")).isTrue();
    }

    @Test
    void theDeploymentFalseRefusesEvenWhereTheCatalogueAllows() throws Exception {
        DeploymentRegistry dr = registry("{}", "g|some-model|false");
        assertThat(dr.canTakeAssistantPrefill("g-1")).isFalse();
    }
}
