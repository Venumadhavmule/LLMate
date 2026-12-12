package com.llmate.gateway;

import com.llmate.model.LlmChatRequest;

import java.time.Duration;

/** Per-request overrides read from {@code providerOptions}: timeouts (seconds) and the retry count. */
public final class RequestOverrides {

    private RequestOverrides() {
    }

    /** Seconds (nullable, non-positive = none) to a duration. */
    public static Duration secondsToDuration(Double sec) {
        return sec != null && sec > 0 ? Duration.ofMillis((long) (sec * 1000)) : null;
    }

    /** Per-request {@code providerOptions.timeout} in seconds (number or numeric string), or null. */
    public static Duration timeoutOverride(LlmChatRequest r) {
        if (r == null || r.getProviderOptions() == null) {
            return null;
        }
        Object v = r.getProviderOptions().get("timeout");
        double sec;
        if (v instanceof Number n) {
            sec = n.doubleValue();
        } else if (v instanceof String str) {
            try {
                sec = Double.parseDouble(str.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        } else {
            return null;
        }
        return sec > 0 ? Duration.ofMillis((long) (sec * 1000)) : null;
    }

    /**
     * Per-request {@code providerOptions.stream_timeout} (LiteLLM {@code stream_timeout}), seconds: maximum wait for
     * the first chunk of a stream. Falls back to {@code timeout} when absent.
     */
    public static Duration streamTimeoutOverride(LlmChatRequest r) {
        if (r != null && r.getProviderOptions() != null && r.getProviderOptions().get("stream_timeout") != null) {
            Object v = r.getProviderOptions().get("stream_timeout");
            try {
                double sec = v instanceof Number n ? n.doubleValue() : Double.parseDouble(v.toString().trim());
                return sec > 0 ? Duration.ofMillis((long) (sec * 1000)) : null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return timeoutOverride(r);
    }

    /** Per-request {@code providerOptions.stream_idle_timeout}, seconds: maximum gap between two stream chunks. */
    public static Duration streamIdleTimeoutOverride(LlmChatRequest r) {
        if (r == null || r.getProviderOptions() == null || r.getProviderOptions().get("stream_idle_timeout") == null) {
            return null;
        }
        Object v = r.getProviderOptions().get("stream_idle_timeout");
        try {
            double sec = v instanceof Number n ? n.doubleValue() : Double.parseDouble(v.toString().trim());
            return sec > 0 ? Duration.ofMillis((long) (sec * 1000)) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Per-request retry override ({@code providerOptions.num_retries}, LiteLLM {@code num_retries}). */
    public static Integer retriesOverride(LlmChatRequest r) {
        if (r == null || r.getProviderOptions() == null) {
            return null;
        }
        Object v = r.getProviderOptions().get("num_retries");
        if (v instanceof Number n) {
            return Math.max(0, n.intValue());
        }
        if (v instanceof String str) {
            try {
                return Math.max(0, Integer.parseInt(str.trim()));
            } catch (NumberFormatException ignore) {
                return null;
            }
        }
        return null;
    }
}
