package com.llmate.routing;

import com.llmate.exception.LlmFailureKind;
import java.time.Duration;

/**
 * Observer of routing events (LiteLLM success / failure callbacks, {@code fallback_event_handlers}, cooldown callbacks).
 * Declare Spring beans of this type; every method has a no-op default. Must not throw or block.
 */
public interface RoutingListener {

    /** A call is about to be sent to {@code target} (every attempt, retries included). */
    default void onAttempt(String target) { }

    /** A chat call was answered from the response cache ({@code group} may be null). */
    default void onCacheHit(String group) { }

    default void onFailure(String target, LlmFailureKind kind) { }

    default void onRetry(String target, LlmFailureKind kind) { }

    default void onFallback(String from, String to, LlmFailureKind kind) { }

    default void onServed(String target, int fallbackDepth) { }

    /** Final summary of one chat, stream or non-chat call (audit logging); fired once per call, success or failure. */
    default void onDecision(RoutingDecision decision) { }

    /** A deployment key ({@code id/model}) entered cooldown for {@code duration}. */
    default void onCooldown(String target, Duration duration, LlmFailureKind kind) { }
}
