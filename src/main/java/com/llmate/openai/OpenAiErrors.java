package com.llmate.openai;

import com.llmate.exception.LlmErrorCode;
import java.util.LinkedHashMap;
import java.util.Map;

/** OpenAI error body {@code {"error":{message,type,param,code}}} for the {@code /v1} endpoints. */
public final class OpenAiErrors {

    private OpenAiErrors() {
    }

    public static Map<String, Object> body(String message, String type, String param, String code) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("message", message == null ? "" : message);
        e.put("type", type);
        e.put("param", param);
        e.put("code", code);
        return Map.of("error", e);
    }

    /** OpenAI {@code type} of an LLMate error code. */
    public static String typeOf(LlmErrorCode c) {
        return switch (c) {
            case LLM_BAD_REQUEST, LLM_CONTEXT_WINDOW, LLM_CONTENT_POLICY, LLM_PROVIDER_NOT_FOUND -> "invalid_request_error";
            case LLM_AUTH_FAILED -> "authentication_error";
            case LLM_PERMISSION_DENIED -> "permission_error";
            case LLM_RATE_LIMIT -> "rate_limit_error";
            case LLM_BUDGET_EXCEEDED -> "insufficient_quota";
            default -> "server_error";
        };
    }

    /** OpenAI {@code code} of an LLMate error code (null when OpenAI has no equivalent). */
    public static String codeOf(LlmErrorCode c) {
        return switch (c) {
            case LLM_CONTEXT_WINDOW -> "context_length_exceeded";
            case LLM_CONTENT_POLICY -> "content_policy_violation";
            case LLM_PROVIDER_NOT_FOUND -> "model_not_found";
            case LLM_AUTH_FAILED -> "invalid_api_key";
            case LLM_RATE_LIMIT -> "rate_limit_exceeded";
            case LLM_BUDGET_EXCEEDED -> "insufficient_quota";
            case LLM_TIMEOUT -> "timeout";
            default -> null;
        };
    }
}
