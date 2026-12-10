package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmException;
import com.llmate.gateway.LlmGateway;
import com.llmate.memory.LlmChatMemoryService;
import com.llmate.provider.ProviderRegistry;
import java.util.List;

/** Public bridge to the package-private {@link RouterTestSupport} for tests in other packages. */
public final class RouterTestSupportAccess {

    private RouterTestSupportAccess() {
    }

    public record Fixture(LlmGateway gateway, ProviderRegistry registry, LlmateProperties props, LlmRouter router,
            RouterTestSupport.FakeAdapter adapter) {
        public int callCount() {
            return adapter.calls.size();
        }

        public com.llmate.model.LlmChatRequest lastRequest() {
            return adapter.calls.get(adapter.calls.size() - 1);
        }
    }

    public static Fixture scripted(String id, String text) {
        return of(new RouterTestSupport.FakeAdapter(id).thenOk(text));
    }

    /** As {@link #scripted} with the response cache enabled. */
    public static Fixture scriptedCached(String id, String text) {
        var a = new RouterTestSupport.FakeAdapter(id).thenOk(text);
        var rig = new RouterTestSupport.Rig().configure(p -> p.getCache().setEnabled(true)).build(a);
        return new Fixture(rig.gateway, rig.registry, rig.props, rig.router, a);
    }

    /** As {@link #scripted}, with extra configuration (e.g. a {@code model-list} entry) applied before the startup. */
    public static Fixture scriptedWith(String id, String text, java.util.function.Consumer<LlmateProperties> configure) {
        var a = new RouterTestSupport.FakeAdapter(id).thenOk(text);
        var rig = new RouterTestSupport.Rig().configure(configure).build(a);
        return new Fixture(rig.gateway, rig.registry, rig.props, rig.router, a);
    }

    /** A scripted fake served through a configured model group {@code group} (its provider type is the fake factory's). */
    public static Fixture scriptedGroup(String id, String text, String group) {
        var a = new RouterTestSupport.FakeAdapter(id).thenOk(text);
        var props = new LlmateProperties();
        var e = new LlmateProperties.ModelEntry();
        e.setName(group);
        e.setProvider("openai-compatible");
        e.setModel("m");
        e.setApiKey("k");
        e.setBaseUrl("http://x");
        props.getModelList().add(e);
        var providers = new ProviderRegistry(List.of(a));
        var deployments = new DeploymentRegistry(props, providers, List.of(new DeploymentGroupTest.FakeFactory()), () -> 0.0);
        var router = new LlmRouter(providers, props, deployments);
        var gateway = new LlmGateway(router, providers, List.of(), new LlmChatMemoryService(), props,
                new RetryPolicy(props), RoutingMetrics.none(), d -> { }, () -> 0.0);
        return new Fixture(gateway, providers, props, router, a);
    }

    public static Fixture streaming(String id, String... deltas) {
        return of(new RouterTestSupport.FakeAdapter(id).thenStream(() -> RouterTestSupport.tokens(id, deltas)));
    }

    public static Fixture failing(String id, LlmException e) {
        return of(new RouterTestSupport.FakeAdapter(id).thenFail(e));
    }

    private static Fixture of(RouterTestSupport.FakeAdapter a) {
        var rig = new RouterTestSupport.Rig().build(a);
        return new Fixture(rig.gateway, rig.registry, rig.props, rig.router, a);
    }
}
