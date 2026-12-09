package com.llmate.routing;

import com.llmate.model.LlmChatRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

/** {@code llmate.cache.type=disk}: a restarted gateway on the same directory serves what the first one cached. */
class DiskCacheGatewayTest {

    @TempDir Path dir;

    private Rig rig(FakeAdapter a) {
        return new Rig().configure(p -> {
            p.getRouting().setDefaultProvider("openai");
            p.getRouting().setDefaultModel("m");
            p.getCache().setEnabled(true);
            p.getCache().setType("disk");
            p.getCache().setDiskDirectory(dir.toString());
        }).build(a);
    }

    private static LlmChatRequest req() {
        return LlmChatRequest.builder().provider("openai").model("gpt-4o").userMessage("hi").providerOptions(Map.of()).build();
    }

    @Test
    void cacheSurvivesAGatewayRestart() {
        FakeAdapter a1 = new FakeAdapter("openai").thenOk("hello");
        assertThat(rig(a1).gateway.chat(req()).isCacheHit()).isFalse();
        FakeAdapter a2 = new FakeAdapter("openai").thenOk("other");
        var second = rig(a2).gateway.chat(req());
        assertThat(second.isCacheHit()).isTrue();
        assertThat(second.firstContent()).isEqualTo("hello");
        assertThat(a2.calls).isEmpty();
    }
}
