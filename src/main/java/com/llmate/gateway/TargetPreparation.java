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
        return affinityHeader(forwardClientHeaders(fileIds(customTools(allowedToolsChoice(capabilityCheck(routed, target), target), target), target),
                target), target);
    }

    /** Provider types that send OpenAI {@code custom} (freeform) tools as received: the wire adapters. */
    static final Set<String> CUSTOM_TOOL_PROVIDER_TYPES = Set.of("openai-passthrough", "azure-openai-passthrough");

    /**
     * OpenAI {@code custom} tools reach only wire deployments (the Spring AI adapters build function tools only);
     * elsewhere they are dropped with drop-params (with a tool_choice naming one), else 400.
     */
    LlmChatRequest customTools(LlmChatRequest routed, ProviderResolution target) {
        var tools = routed.getTools();
        if (tools == null || tools.stream().noneMatch(t -> "custom".equals(t.get("type")))) {
            return routed;
        }
        String type = router.deployments().deploymentOf(target).map(com.llmate.routing.Deployment::providerType).orElse(null);
        if (type != null && CUSTOM_TOOL_PROVIDER_TYPES.contains(type.toLowerCase(java.util.Locale.ROOT))) {
            return routed;
        }
        if (dropsParams(target)) {
            log.debug("drop-params on {}: dropping custom tools", target.describe());
            var kept = tools.stream().filter(t -> !"custom".equals(t.get("type"))).toList();
            routed.setTools(kept.isEmpty() ? null : kept);
            if (kept.isEmpty() || routed.getToolChoice() instanceof Map<?, ?> m && "custom".equals(m.get("type"))) {
                routed.setToolChoice(null);
            }
            return routed;
        }
        throw new com.llmate.exception.LlmProviderException(target.resolvedProvider(),
                "HTTP 400: custom tools are only sent to " + String.join(", ", new java.util.TreeSet<>(CUSTOM_TOOL_PROVIDER_TYPES))
                        + " deployments, got " + (type == null ? target.resolvedProvider() : type)
                        + ". Use function tools, or set drop-params to drop the custom tools.",
                400, com.llmate.exception.LlmFailureKind.UNSUPPORTED_PARAMS, null, null);
    }

    /**
     * OpenAI {@code file} parts that only name an uploaded file ({@code file_id}) reach only wire deployments (the
     * file lives at the upstream; the Spring AI adapters send inline data only); elsewhere they are dropped with
     * drop-params, else 400.
     */
    LlmChatRequest fileIds(LlmChatRequest routed, ProviderResolution target) {
        if (routed.getMessages() == null || routed.getMessages().stream().noneMatch(com.llmate.model.LlmMessage::hasFileIds)) {
            return routed;
        }
        String type = router.deployments().deploymentOf(target).map(com.llmate.routing.Deployment::providerType).orElse(null);
        if (type != null && CUSTOM_TOOL_PROVIDER_TYPES.contains(type.toLowerCase(java.util.Locale.ROOT))) {
            return routed;
        }
        if (dropsParams(target)) {
            log.debug("drop-params on {}: dropping file_id content parts", target.describe());
            routed.setMessages(routed.getMessages().stream().map(m -> !m.hasFileIds() ? m : m.toBuilder()
                    .files(m.getFiles().stream().filter(f -> f.get("file_data") != null).toList()).build()).toList());
            return routed;
        }
        throw new com.llmate.exception.LlmProviderException(target.resolvedProvider(),
                "HTTP 400: file content parts with a file_id are only sent to "
                        + String.join(", ", new java.util.TreeSet<>(CUSTOM_TOOL_PROVIDER_TYPES)) + " deployments, got "
                        + (type == null ? target.resolvedProvider() : type)
                        + ". Send the file inline as file_data, or set drop-params to drop these parts.",
                400, com.llmate.exception.LlmFailureKind.UNSUPPORTED_PARAMS, null, null);
    }

    /**
     * LiteLLM {@code drops_unsupported_allowed_tools_tool_choice}: an {@code allowed_tools} tool_choice goes only to
     * OpenAI-speaking targets; elsewhere it is dropped with drop-params (the model may then call any tool), else 400.
     */
    LlmChatRequest allowedToolsChoice(LlmChatRequest routed, ProviderResolution target) {
        if (!com.llmate.routing.ToolChoices.isAllowedTools(routed.getToolChoice())) {
            return routed;
        }
        String type = router.deployments().deploymentOf(target).map(com.llmate.routing.Deployment::providerType)
                .orElse(target.resolvedProvider());
        if (type != null && com.llmate.routing.ToolChoices.ALLOWED_TOOLS_PROVIDER_TYPES.contains(type.toLowerCase(java.util.Locale.ROOT))) {
            return routed;
        }
        if (dropsParams(target)) {
            log.debug("drop-params on {}: dropping the allowed_tools tool_choice", target.describe());
            routed.setToolChoice(null);
            return routed;
        }
        throw new com.llmate.exception.LlmProviderException(target.resolvedProvider(),
                "HTTP 400: tool_choice type 'allowed_tools' is only supported for "
                        + String.join(", ", new java.util.TreeSet<>(com.llmate.routing.ToolChoices.ALLOWED_TOOLS_PROVIDER_TYPES))
                        + ", got " + type + ". Send only the allowed tools in `tools` with tool_choice='auto' or 'required', "
                        + "or set drop-params to drop the tool_choice, which lets the model call any tool in `tools`.",
                400, com.llmate.exception.LlmFailureKind.UNSUPPORTED_PARAMS, null, null);
    }
}
