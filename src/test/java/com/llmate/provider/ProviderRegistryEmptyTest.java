package com.llmate.provider;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** An empty registry is legal (tests and bare contexts build one); it only logs a warning, which test logging silences. */
class ProviderRegistryEmptyTest {

    @Test
    void emptyRegistryIsConstructedWithoutAdapters() {
        ProviderRegistry registry = new ProviderRegistry(List.of());
        assertThat(registry.size()).isZero();
        assertThat(registry.all()).isEmpty();
    }
}
