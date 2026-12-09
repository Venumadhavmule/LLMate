package com.llmate.routing;

import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.MessageRole;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Vision / tools / response-schema pre-filter. */
class CapabilityCheckTest {

    private static LlmChatRequest withImage(String model) {
        return LlmChatRequest.builder().provider("openai").model(model)
                .message(new LlmMessage(MessageRole.USER, "see", null, null, List.of("http://x/y.png"))).build();
    }

    @Test
    void missingCapabilitiesAreNamed() {
        var info = new ModelCatalog.Info(1000, null, null, "chat", false, false, false);
        var r = LlmChatRequest.builder().model("m").message(new LlmMessage(MessageRole.USER, "x", null, null, List.of("u")))
                .tools(List.of(Map.of("type", "function"))).responseFormat("json_schema").build();
        assertThat(CapabilityCheck.missing(r, info)).containsExactly("vision", "tools", "response_schema");
        assertThat(CapabilityCheck.missing(r, null)).isEmpty();
    }

    @Test
    void audioNeedsAModelThatIsNotKnownToLackIt() {
        var r = LlmChatRequest.builder().model("m").message(new LlmMessage(MessageRole.USER, "x", null, null, null,
                List.of("data:audio/wav;base64,AAAA"))).build();
        var no = new ModelCatalog.Info(1000, null, null, "chat", true, true, true, null, null, null, null, null,
                null, null, null, null, null, null, null, false);
        assertThat(CapabilityCheck.missing(r, no)).containsExactly("audio");
        assertThat(CapabilityCheck.drop(r, List.of("audio")).getMessages().get(0).hasAudio()).isFalse();
        // unknown flag and unknown model are allowed
        assertThat(CapabilityCheck.missing(r, new ModelCatalog.Info(1000, null, null, "chat", true, true, true))).isEmpty();
        assertThat(CapabilityCheck.missing(r, null)).isEmpty();
    }

    @Test
    void videoNeedsAModelThatIsNotKnownToLackIt() {
        var r = LlmChatRequest.builder().model("m").message(new LlmMessage(MessageRole.USER, "x", null, null,
                List.of("http://x/y.png"), null, List.of("http://x/clip.mp4"))).build();
        var no = new ModelCatalog.Info(1000, null, null, "chat", true, true, true, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, false);
        assertThat(CapabilityCheck.missing(r, no)).containsExactly("video");
        var dropped = CapabilityCheck.drop(r, List.of("video")).getMessages().get(0);
        assertThat(dropped.hasVideo()).isFalse();
        assertThat(dropped.hasImages()).isTrue();
        // dropping the image keeps the video
        assertThat(CapabilityCheck.drop(r, List.of("vision")).getMessages().get(0).hasVideo()).isTrue();
        // unknown flag and unknown model are allowed
        assertThat(CapabilityCheck.missing(r, new ModelCatalog.Info(1000, null, null, "chat", true, true, true))).isEmpty();
        assertThat(CapabilityCheck.missing(r, null)).isEmpty();
    }

    @Test
    void videoUrlPartBecomesAVideoOnTheMessage() throws Exception {
        var dto = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                "{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"watch\"},"
                        + "{\"type\":\"video_url\",\"video_url\":{\"url\":\"gs://b/clip.mp4\"}}]}",
                com.llmate.dto.ChatMessageDto.class);
        LlmMessage m = dto.toModel();
        assertThat(m.getContent()).isEqualTo("watch");
        assertThat(m.getVideo()).containsExactly("gs://b/clip.mp4");
    }

    @Test
    void catalogueCarriesTheVideoFlagFromLiteLlm() {
        var info = ModelCatalog.load(true, null).find("googlegenai", "gemini-2.5-pro");
        assertThat(info).isPresent();
        assertThat(info.get().videoInput()).isTrue();
    }

    @Test
    void inputAudioPartBecomesADataUrlOnTheMessage() throws Exception {
        var dto = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                "{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"hi\"},"
                        + "{\"type\":\"input_audio\",\"input_audio\":{\"data\":\"QUJD\",\"format\":\"mp3\"}}]}",
                com.llmate.dto.ChatMessageDto.class);
        LlmMessage m = dto.toModel();
        assertThat(m.getContent()).isEqualTo("hi");
        assertThat(m.getAudio()).containsExactly("data:audio/mpeg;base64,QUJD");
    }

    @Test
    void audioClipReachesTheSpringMessageAsMedia() {
        var r = LlmChatRequest.builder().model("m").message(new LlmMessage(MessageRole.USER, "x", null, null, null,
                List.of("data:audio/wav;base64,QUJD"))).build();
        var msg = (org.springframework.ai.chat.messages.UserMessage) com.llmate.provider.OpenAiChatSupport.messages(r).get(0);
        assertThat(msg.getMedia()).hasSize(1);
        assertThat(msg.getMedia().get(0).getMimeType().toString()).isEqualTo("audio/wav");
    }

    @Test
    void reasoningEffortNeedsAModelThatIsNotKnownToLackIt() {
        var r = LlmChatRequest.builder().model("m").message(new LlmMessage(MessageRole.USER, "x", null, null, null))
                .reasoningEffort("high").build();
        var no = new ModelCatalog.Info(1000, null, null, "chat", true, true, true, null, null, null, null, null,
                null, null, null, null, null, false);
        assertThat(CapabilityCheck.missing(r, no)).containsExactly("reasoning");
        assertThat(CapabilityCheck.missing(r, new ModelCatalog.Info(1000, null, null, "chat", true, true, true))).isEmpty();
    }

    @Test
    void dropParamsStripsWhatTheModelCannotDoInsteadOfFailing() {
        FakeAdapter a = new FakeAdapter("openai").thenOk("ok");
        Rig rig = new Rig().configure(p -> {
            p.getRouting().setCapabilityCheck(true);
            p.getRouting().setDropParams(true);
        }).build(a);
        var req = withImage("gpt-3.5-turbo");
        req.setTools(List.of(Map.of("type", "function")));
        assertThat(rig.gateway.chat(req).getServedBy()).isNotNull();
        assertThat(a.calls).hasSize(1);
        assertThat(a.calls.get(0).getMessages().get(0).hasImages()).isFalse();
        assertThat(a.calls.get(0).getTools()).isNotNull(); // the catalogue says gpt-3.5 does tools: kept
    }

    @Test
    void unsupportedParamsFallBackOnlyWhileTheirOwnSwitchIsOn() {
        for (boolean on : new boolean[] {true, false}) {
            FakeAdapter vision = new FakeAdapter("anthropic").thenOk("seen");
            FakeAdapter text = new FakeAdapter("openai").thenOk("never");
            Rig rig = new Rig().configure(p -> {
                p.getRouting().setCapabilityCheck(true);
                p.getRouting().setFallbackOnBadRequest(false);   // independent of the switch under test
                p.getRouting().setFallbackOnUnsupportedParams(on);
                p.getRouting().getFallbackChains().put("*", List.of("anthropic/claude-sonnet-4-5"));
            }).build(text, vision);
            if (on) {
                assertThat(rig.gateway.chat(withImage("gpt-3.5-turbo")).getServedBy()).startsWith("anthropic/");
            } else {
                assertThatThrownBy(() -> rig.gateway.chat(withImage("gpt-3.5-turbo"))).isInstanceOf(LlmException.class);
                assertThat(vision.calls).isEmpty();
            }
        }
    }

    @Test
    void candidatesListTheCapabilityDrops() {
        var props = new com.llmate.config.LlmateProperties();
        props.getRouting().setCapabilityCheck(true);
        props.getRouting().setExposeDecision(true);
        var list = new java.util.ArrayList<com.llmate.config.LlmateProperties.ModelEntry>();
        for (String d : new String[] {"gpt-3.5-turbo", "gpt-4o"}) {
            var e = new com.llmate.config.LlmateProperties.ModelEntry();
            e.setName("g");
            e.setModel(d);
            e.setModelInfoKey("openai/" + d);
            e.setBaseUrl("http://x");
            e.setWeight(1.0);
            list.add(e);
        }
        props.setModelList(list);
        var registry = new com.llmate.provider.ProviderRegistry(List.of());
        com.llmate.provider.ProviderClientFactory f = new com.llmate.provider.ProviderClientFactory() {
            public String providerType() { return "openai-compatible"; }
            public com.llmate.provider.LlmProviderAdapter create(com.llmate.routing.Deployment d) { return new FakeAdapter(d.id()).thenOk("x"); }
        };
        var dr = new DeploymentRegistry(props, registry, List.of(f), () -> 0.0);
        var router = new LlmRouter(registry, props, dr);
        var metrics = RoutingMetrics.none();
        List<RoutingDecision> seen = new java.util.ArrayList<>();
        metrics.addListener(new RoutingListener() {
            @Override public void onDecision(RoutingDecision d) { seen.add(d); }
        });
        var gw = new com.llmate.gateway.LlmGateway(router, registry, List.of(), new com.llmate.memory.LlmChatMemoryService(),
                props, new RetryPolicy(props), metrics, d -> { }, () -> 0.0);
        var req = withImage("g");
        req.setProvider(null);
        gw.chat(req);
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).candidates()).extracting(c -> c.get("key") + "=" + c.get("status"))
                .anyMatch(x -> x.startsWith("g-1/") && x.contains("capability: vision"))
                .anyMatch(x -> x.startsWith("g-2/") && x.endsWith("eligible"));
    }

    @Test
    void offByDefaultThenRefusesATargetWithoutVision() {
        FakeAdapter off = new FakeAdapter("openai").thenOk("ok");
        new Rig().build(off).gateway.chat(withImage("gpt-3.5-turbo"));
        assertThat(off.calls).hasSize(1);

        FakeAdapter on = new FakeAdapter("openai").thenOk("never");
        Rig rig = new Rig().configure(p -> p.getRouting().setCapabilityCheck(true)).build(on);
        assertThatThrownBy(() -> rig.gateway.chat(withImage("gpt-3.5-turbo")))
                .isInstanceOf(LlmException.class)
                .satisfies(e -> assertThat(((LlmException) e).failureKind()).isEqualTo(LlmFailureKind.UNSUPPORTED_PARAMS))
                .hasMessageContaining("vision");
        assertThat(on.calls).isEmpty();
        rig.gateway.chat(withImage("gpt-4o"));
    }

    @Test
    void groupSkipsTheIncapableDeploymentAtPickTime() {
        var props = new com.llmate.config.LlmateProperties();
        props.getRouting().setCapabilityCheck(true);
        var list = new java.util.ArrayList<com.llmate.config.LlmateProperties.ModelEntry>();
        for (String[] d : new String[][]{{"gpt-3.5-turbo"}, {"gpt-4o"}}) {
            var e = new com.llmate.config.LlmateProperties.ModelEntry();
            e.setName("g");
            e.setModel(d[0]);
            e.setModelInfoKey("openai/" + d[0]);
            if (d[0].equals("gpt-3.5-turbo")) {
                e.setSupportsVision(false);
            } else {
                e.setSupportsVision(true); // overrides win over the catalogue
            }
            e.setBaseUrl("http://x");
            e.setWeight(1.0);
            list.add(e);
        }
        props.setModelList(list);
        var made = new java.util.LinkedHashMap<String, FakeAdapter>();
        com.llmate.provider.ProviderClientFactory f = new com.llmate.provider.ProviderClientFactory() {
            public String providerType() { return "openai-compatible"; }
            public com.llmate.provider.LlmProviderAdapter create(com.llmate.routing.Deployment d) {
                return made.computeIfAbsent(d.id(), FakeAdapter::new);
            }
        };
        var registry = new com.llmate.provider.ProviderRegistry(List.of());
        var dr = new DeploymentRegistry(props, registry, List.of(f), () -> 0.0); // always picks the first (no vision)
        var router = new LlmRouter(registry, props, dr);
        var gw = new com.llmate.gateway.LlmGateway(router, registry, List.of(), new com.llmate.memory.LlmChatMemoryService(),
                props, new RetryPolicy(props), RoutingMetrics.none(), d -> { }, () -> 0.0);
        made.get("g-1").thenOk("never");
        made.get("g-2").thenOk("seen");
        var req = withImage("g");
        req.setProvider(null);
        assertThat(gw.chat(req).getServedBy()).isEqualTo("g-2/gpt-4o");
        assertThat(made.get("g-1").calls).isEmpty();
    }

    @Test
    void deploymentSupportsFlagsOverrideTheCatalogue() {
        var props = new com.llmate.config.LlmateProperties();
        var e = new com.llmate.config.LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("gpt-3.5-turbo");
        e.setBaseUrl("http://x");
        e.setSupportsVision(true);
        props.setModelList(new java.util.ArrayList<>(List.of(e)));
        var registry = new com.llmate.provider.ProviderRegistry(List.of());
        com.llmate.provider.ProviderClientFactory f = new com.llmate.provider.ProviderClientFactory() {
            public String providerType() { return "openai-compatible"; }
            public com.llmate.provider.LlmProviderAdapter create(Deployment d) { return new FakeAdapter(d.id()); }
        };
        var dr = new DeploymentRegistry(props, registry, List.of(f), () -> 0.0);
        var info = dr.info(dr.deployments("g").get(0)).orElseThrow();
        assertThat(info.vision()).isTrue();
    }

    @Test
    void audioAndReasoningFlagsOverrideTheCatalogue() {
        var props = new com.llmate.config.LlmateProperties();
        var e = new com.llmate.config.LlmateProperties.ModelEntry();
        e.setName("g");
        e.setModel("gpt-3.5-turbo");
        e.setBaseUrl("http://x");
        e.setSupportsAudioInput(false);
        e.setSupportsReasoning(false);
        props.setModelList(new java.util.ArrayList<>(List.of(e)));
        var registry = new com.llmate.provider.ProviderRegistry(List.of());
        com.llmate.provider.ProviderClientFactory f = new com.llmate.provider.ProviderClientFactory() {
            public String providerType() { return "openai-compatible"; }
            public com.llmate.provider.LlmProviderAdapter create(Deployment d) { return new FakeAdapter(d.id()); }
        };
        var dr = new DeploymentRegistry(props, registry, List.of(f), () -> 0.0);
        var info = dr.info(dr.deployments("g").get(0)).orElseThrow();
        assertThat(info.audioInput()).isFalse();
        assertThat(info.reasoning()).isFalse();
    }
}
