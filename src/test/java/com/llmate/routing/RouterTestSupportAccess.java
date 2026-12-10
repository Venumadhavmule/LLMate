package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmException;
import com.llmate.gateway.LlmGateway;
import com.llmate.provider.ProviderRegistry;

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
