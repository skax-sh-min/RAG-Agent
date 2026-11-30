package com.example.ragagent.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ChatImageAnalysisSkipRegistryTest {
    @Test
    void onlyTheOwnerCanSkipAnActiveTurnAndOtherTurnsAreUnaffected() {
        var registry = new ChatImageAnalysisSkipRegistry();
        registry.begin("owner", "first");
        registry.begin("owner", "second");
        registry.requestSkip("other", "second");
        assertThat(registry.isSkipRequested("second")).isFalse();
        registry.requestSkip("owner", "second");
        registry.end("first");
        assertThat(registry.isSkipRequested("first")).isFalse();
        assertThat(registry.isSkipRequested("second")).isTrue();
        registry.end("second");
        registry.requestSkip("owner", "second");
        assertThat(registry.isSkipRequested("second")).isFalse();
    }
}
