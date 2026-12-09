package com.llmate.routing;

import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;

import java.util.Map;

/**
 * Pre-call context-window filter (LiteLLM {@code pre_call_checks}). The prompt size is estimated
 * (chars / 4), so a target is rejected only when the estimate exceeds {@code window x tolerance}.
 * Raises a typed CONTEXT_WINDOW_EXCEEDED failure, which the context-window fallback chain handles.
 */
public final class ContextWindowCheck {

    private final Map<String, Integer> windows;
    private final double tolerance;

    public ContextWindowCheck(Map<String, Integer> windows, double tolerance) {
        this.windows = windows != null ? windows : Map.of();
        this.tolerance = tolerance;
    }

    public static int estimateTokens(LlmChatRequest r) {
        long chars = 0;
        for (LlmMessage m : r.getMessages()) {
            chars += m.getContent() != null ? m.getContent().length() : 0;
        }
        return (int) Math.min(Integer.MAX_VALUE, chars / 4);
    }

    /** Window of the target, from {@code provider/model} first then the bare model; null if unknown. */
    Integer windowOf(String provider, String model) {
        Integer w = windows.get(provider + "/" + model);
        return w != null ? w : windows.get(model);
    }

    /** @throws LlmProviderException CONTEXT_WINDOW_EXCEEDED when the prompt cannot fit */
    public void check(LlmChatRequest routed, String provider, String model) {
        if (tolerance <= 0 || windows.isEmpty() || model == null) {
            return;
        }
        Integer window = windowOf(provider, model);
        if (window == null || window <= 0) {
            return;
        }
        int estimate = estimateTokens(routed);
        if (estimate > window * tolerance) {
            throw new LlmProviderException(provider, "HTTP 400: prompt of about " + estimate
                    + " tokens exceeds the context window of " + model + " (" + window + ")",
                    400, LlmFailureKind.CONTEXT_WINDOW_EXCEEDED, null, null);
        }
    }
}
