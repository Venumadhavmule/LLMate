package com.llmate.gateway;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmException;
import com.llmate.model.LlmCapability;
import com.llmate.model.LlmChatRequest;
import com.llmate.routing.ClientHeaders;
import com.llmate.routing.ContextWindowCheck;
import com.llmate.routing.Cooldowns;
import com.llmate.routing.LlmRouter;
import com.llmate.routing.ProviderResolution;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Prepares a request for one target of the call loops (parity refactor 18.2 b): the fallback override, the
 * context-window and capability checks, the client headers and affinity header, and the candidate labels of
 * {@code /route}. No behaviour change: moved from {@link LlmGateway}.
 */
final class TargetPreparation {

    private static final Logger log = LoggerFactory.getLogger(TargetPreparation.class);

    private final LlmRouter router;
    private final LlmateProperties props;
    private final ContextWindowCheck contextWindow;
    private final Cooldowns cooldowns;
    private final CostService costs;

    TargetPreparation(LlmRouter router, LlmateProperties props, ContextWindowCheck contextWindow, Cooldowns cooldowns,
            CostService costs) {
        this.router = router;
        this.props = props;
        this.contextWindow = contextWindow;
        this.cooldowns = cooldowns;
        this.costs = costs;
    }

    /**
     * {@code llmate.routing.fallback-overrides}: when {@code target} is not the first target tried, its configured
     * temperature / max tokens replace the request's (LiteLLM dict fallback targets).
     */
    LlmChatRequest applyFallbackOverride(Set<String> attempted, ProviderResolution target, LlmChatRequest routed) {
        var overrides = props.getRouting().getFallbackOverrides();
        if (overrides.isEmpty() || attempted.isEmpty() || attempted.iterator().next().equals(target.describe())) {
            return routed;
        }
        var o = overrides.get(target.describe());
        if (o == null) {
            return routed;
        }
        if (o.getTemperature() != null) {
            routed.setTemperature(o.getTemperature());
        }
        if (o.getMaxTokens() != null) {
            routed.setMaxTokens(o.getMaxTokens());
        }
        return routed;
    }


    /** A chat failover target must serve chat ({@code supported-endpoints}) and pass the capability predicate, when set. */
    java.util.function.Predicate<ProviderResolution> chatUsable(java.util.function.Predicate<ProviderResolution> capable) {
        return r -> router.deployments().serves(r.resolvedProvider(), LlmCapability.CHAT) && (capable == null || capable.test(r));
    }

    java.util.function.Predicate<ProviderResolution> capable(LlmChatRequest r) {
        if (!props.getRouting().isCapabilityCheck()) {
            return null;
        }
        return t -> dropsParams(t) || com.llmate.routing.CapabilityCheck.missing(r, costs.infoOf(t).orElse(null)).isEmpty();
    }

    /**
     * Candidates the request cannot use are marked: {@code capability: vision, tools...} (capability check on, no
     * drop-params) and {@code context-window} (prompt above the window). Only the eligible ones are re-labelled.
     */
    List<java.util.Map<String, String>> annotated(LlmChatRequest request, List<java.util.Map<String, String>> in) {
        if (in.isEmpty()) {
            return in;
        }
        List<java.util.Map<String, String>> out = new ArrayList<>();
        for (var c : in) {
            String key = c.get("key");
            int slash = key == null ? -1 : key.indexOf('/');
            if (slash < 0 || !"eligible".equals(c.get("status"))) {
                out.add(c);
                continue;
            }
            var t = new ProviderResolution(null, key.substring(0, slash), key.substring(slash + 1));
            String status = c.get("status");
            if (props.getRouting().isCapabilityCheck() && !dropsParams(t)) {
                var missing = com.llmate.routing.CapabilityCheck.missing(request, costs.infoOf(t).orElse(null));
                if (!missing.isEmpty()) {
                    status = "capability: " + String.join(", ", missing);
                }
            }
            if ("eligible".equals(status)) {
                try {
                    contextWindow.check(request, t.resolvedProvider(), t.resolvedModel(),
                            router.deployments().maxInputTokensOf(t));
                } catch (LlmException e) {
                    status = "context-window";
                }
            }
            out.add(Map.of("key", key, "status", status));
        }
        return out;
    }

    /** {@code drop-params}: the deployment's own setting, else the router default. */
    boolean dropsParams(ProviderResolution t) {
        Boolean own = router.deployments().deploymentOf(t).map(d -> router.deployments().dropParamsOf(d.id())).orElse(null);
        return own != null ? own : props.getRouting().isDropParams();
    }

    /** An incapable primary is swapped for the first capable, usable sibling; none: kept (the call then fails with a 400). */
    ProviderResolution capablePrimary(LlmChatRequest r, ProviderResolution primary) {
        var ok = capable(r);
        if (ok == null || primary.group() == null || ok.test(primary)) {
            return primary;
        }
        return router.deployments().siblings(primary, router.effectiveTags(r)).stream()
                .filter(ok).filter(x -> !cooldowns.isCoolingDown(x.describe())).findFirst().orElse(primary);
    }

    /** Client headers go upstream only for the model groups listed in {@code routing.forward-client-headers}. */
    LlmChatRequest forwardClientHeaders(LlmChatRequest routed, ProviderResolution target) {
        return ClientHeaders.applyTo(routed, target, props.getRouting().getForwardClientHeaders());
    }

    /** Forwards the session id upstream as the deployment's {@code provider-affinity-header}, through {@code http_headers}. */
    LlmChatRequest affinityHeader(LlmChatRequest routed, ProviderResolution target) {
        String name = router.deployments().affinityHeaderOf(target.resolvedProvider());
        String session = name == null ? null : LlmRouter.sessionId(routed);
        if (session == null) {
            return routed;
        }
        Map<String, Object> o = new java.util.HashMap<>(routed.getProviderOptions());
        Map<String, String> h = new java.util.HashMap<>();
        if (o.get("http_headers") instanceof Map<?, ?> m) {
            m.forEach((k, v) -> h.put(String.valueOf(k), String.valueOf(v)));
        }
        h.put(name, session);
        o.put("http_headers", h);
        routed.setProviderOptions(o);
        return routed;
    }

    LlmChatRequest capabilityCheck(LlmChatRequest routed, ProviderResolution target) {
        if (!props.getRouting().isCapabilityCheck()) {
            return routed;
        }
        if (dropsParams(target)) {
            var missing = com.llmate.routing.CapabilityCheck.missing(routed, costs.infoOf(target).orElse(null));
            if (!missing.isEmpty()) {
                log.debug("drop-params on {}: dropping {}", target.describe(), missing);
                return com.llmate.routing.CapabilityCheck.drop(routed, missing);
            }
            return routed;
        }
        com.llmate.routing.CapabilityCheck.check(routed, target.resolvedProvider(), target.resolvedModel(),
                costs.infoOf(target));
        return routed;
    }

    /**
     * Everything between "target chosen" and "adapter called" (parity refactor 18.2 b): the fallback override, the
     * context-window check, the capability check (drop-params or refusal), the forwarded client headers and the
     * session affinity header. {@code attempted} already holds {@code target}, as in the call loops.
     */
    LlmChatRequest prepare(Set<String> attempted, ProviderResolution target, LlmChatRequest base) {
        LlmChatRequest routed = applyFallbackOverride(attempted, target,
                base.withProviderAndModel(target.resolvedProvider(), target.resolvedModel()));
        contextWindow.check(routed, target.resolvedProvider(), target.resolvedModel(),
                router.deployments().maxInputTokensOf(target));
        return affinityHeader(forwardClientHeaders(capabilityCheck(routed, target), target), target);
    }
}
