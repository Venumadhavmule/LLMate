package com.llmate.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.llmate.dto.ChatRequestDto;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Typed tags / sessionId / priority end up in providerOptions, where the router reads them; explicit options win. */
class TypedRoutingFieldsTest {

    @Test
    void typedFieldsAreFolded() {
        var body = new ChatRequestDto();
        body.setTags(List.of("eu"));
        body.setSessionId("s1");
        body.setPriority(3);
        LlmController.applyTypedRoutingFields(body);
        assertThat(body.getProviderOptions()).containsEntry("tags", List.of("eu"))
                .containsEntry("session_id", "s1").containsEntry("priority", 3);
    }

    @Test
    void explicitProviderOptionsWin() {
        var body = new ChatRequestDto();
        body.setSessionId("typed");
        body.setProviderOptions(Map.of("session_id", "explicit"));
        LlmController.applyTypedRoutingFields(body);
        assertThat(body.getProviderOptions()).containsEntry("session_id", "explicit");
    }
}
