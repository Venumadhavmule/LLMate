package com.llmate.routing;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ModelCatalogRefresherTest {

    private static final String UPDATE = """
            {"sample_spec": {}, "openai/gpt-4o": {"max_input_tokens": 1000, "input_cost_per_token": 1e-6, "mode": "chat"},
             "openai/brand-new": {"max_input_tokens": 50, "input_cost_per_token": 2e-6, "mode": "chat"}}""";

    @Test
    void refreshOverlaysEntriesAndLeavesTheSharedBundledCatalogueAlone() {
        ModelCatalog shared = ModelCatalog.load(true, null);
        double before = shared.find("openai", "gpt-4o").orElseThrow().inCost();
        ModelCatalog mine = shared.copy();
        var r = new ModelCatalogRefresher(mine, () -> UPDATE, Duration.ofHours(1));
        assertThat(r.refreshOnce()).isEqualTo(2);
        assertThat(mine.find("openai", "gpt-4o").orElseThrow().inCost()).isEqualTo(1.0);
        assertThat(mine.find("openai", "brand-new").orElseThrow().maxInputTokens()).isEqualTo(50);
        assertThat(mine.find("openai", "gpt-4o-mini")).isPresent(); // untouched entries stay
        assertThat(shared.find("openai", "gpt-4o").orElseThrow().inCost()).isEqualTo(before);
        assertThat(shared.find("openai", "brand-new")).isEmpty();
    }

    @Test
    void aFailedOrEmptyDownloadKeepsTheCatalogue() {
        ModelCatalog mine = ModelCatalog.load(true, null).copy();
        int size = mine.size();
        AtomicReference<String> body = new AtomicReference<>("not json");
        var r = new ModelCatalogRefresher(mine, body::get, Duration.ofHours(1));
        assertThat(r.refreshOnce()).isEqualTo(-1);
        body.set("{\"sample_spec\": {}}");
        assertThat(r.refreshOnce()).isEqualTo(-1);
        var boom = new ModelCatalogRefresher(mine, () -> { throw new IllegalStateException("HTTP 503"); }, Duration.ofHours(1));
        assertThat(boom.refreshOnce()).isEqualTo(-1);
        assertThat(mine.size()).isEqualTo(size);
    }
}
