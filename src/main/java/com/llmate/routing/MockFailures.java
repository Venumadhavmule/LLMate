package com.llmate.routing;

import com.llmate.exception.LlmAuthException;
import com.llmate.exception.LlmException;
import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.exception.LlmRateLimitException;
import com.llmate.model.LlmChatRequest;

import java.util.Map;
import java.util.Optional;

/**
 * Failure injection for exercising retry / fallback paths without a real provider failure
 * (LiteLLM {@code mock_testing_*}). Enabled only with {@code llmate.testing.mocks-enabled=true}.
 *
 * <p>Request options: {@code mock_failure} = {@code server_error | rate_limit | context_window |
 * content_policy | auth | timeout | bad_request | unavailable}; {@code mock_failure_count} = how
 * many leading attempts (over the whole request, retries and fallbacks included) fail, default 1.
 */
public final class MockFailures {

    private MockFailures() {
    }

    public static Optional<LlmException> forAttempt(LlmChatRequest request, String provider, int attemptNo) {
        Map<String, Object> opts = request.getProviderOptions();
        if (opts == null || !opts.containsKey("mock_failure")) {
            return Optional.empty();
        }
        int count = 1;
        Object c = opts.get("mock_failure_count");
        if (c instanceof Number n) {
            count = n.intValue();
        } else if (c != null) {
            try {
                count = Integer.parseInt(c.toString());
            } catch (NumberFormatException ignored) {
                // keep default
            }
        }
        if (attemptNo >= count) {
            return Optional.empty();
        }
        String what = String.valueOf(opts.get("mock_failure")).toLowerCase();
        String msg = "mock failure '" + what + "' (attempt " + (attemptNo + 1) + ")";
        return Optional.of(switch (what) {
            case "rate_limit" -> new LlmRateLimitException("[" + provider + "] " + msg, null);
            case "auth" -> new LlmAuthException("[" + provider + "] " + msg);
            case "context_window" -> prov(provider, msg, 400, LlmFailureKind.CONTEXT_WINDOW_EXCEEDED);
            case "content_policy" -> prov(provider, msg, 400, LlmFailureKind.CONTENT_POLICY);
            case "timeout" -> prov(provider, msg, 408, LlmFailureKind.TIMEOUT);
            case "bad_request" -> prov(provider, msg, 400, LlmFailureKind.BAD_REQUEST);
            case "unavailable" -> prov(provider, msg, 503, LlmFailureKind.SERVICE_UNAVAILABLE);
            default -> prov(provider, msg, 500, LlmFailureKind.INTERNAL_SERVER);
        });
    }

    private static LlmProviderException prov(String provider, String msg, int status, LlmFailureKind kind) {
        return new LlmProviderException(provider, msg, status, kind, null, null);
    }
}
