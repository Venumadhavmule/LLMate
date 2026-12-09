package com.llmate.routing;

import com.llmate.model.LlmChatRequest;

import java.util.Optional;

/**
 * Pre-routing step (LiteLLM pre-routing hooks): looks at a chat request before the target is resolved and may
 * return another model name (a group, alias or {@code provider/model}) to route it to. Register an implementation
 * as a Spring bean; hooks run in bean order, the first non-empty answer wins, then the built-in complexity router.
 * Only requests without an explicit provider are offered to hooks.
 */
@FunctionalInterface
public interface PreRoutingHook {
    Optional<String> route(LlmChatRequest request);
}
