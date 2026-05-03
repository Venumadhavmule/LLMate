package com.llmate.exception;

/**
 * Base exception for all LLMate errors.
 * All provider, routing, and gateway errors extend this class.
 */
public class LlmException extends RuntimeException {
    private final LlmErrorCode errorCode;

    public LlmException(LlmErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode != null ? errorCode : LlmErrorCode.LLM_PROVIDER_ERROR;
    }

    public LlmException(LlmErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode != null ? errorCode : LlmErrorCode.LLM_PROVIDER_ERROR;
    }

    public LlmException(String message) {
        this(LlmErrorCode.LLM_PROVIDER_ERROR, message);
    }

    public LlmException(String message, Throwable cause) {
        this(LlmErrorCode.LLM_PROVIDER_ERROR, message, cause);
    }

    public LlmErrorCode getErrorCode() {
        return errorCode;
    }
}
