package com.llmate.routing;

import com.llmate.exception.LlmFailureKind;
import java.time.Duration;

/**
 * Observer of routing events (LiteLLM success / failure callbacks, {@code fallback_event_handlers}, cooldown callbacks).
 * Declare Spring beans of this type; every method has a no-op default. Must not throw or block.
 */
public interface RoutingListener {

    default void onFailure(String target, LlmFailureKind kind) { }

    default void onRetry(String target, LlmFailureKind kind) { }

    default void onFallback(String from, String to, LlmFailureKind kind) { }

    default void onServed(String target, int fallbackDepth) { }

    /** A deployment key ({@code id/model}) entered cooldown for {@code duration}. */
    default void onCooldown(String target, Duration duration, LlmFailureKind kind) { }
}
