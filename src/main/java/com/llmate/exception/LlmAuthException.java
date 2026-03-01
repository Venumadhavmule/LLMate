package com.llmate.exception;

/** Raised when a provider API call fails due to invalid credentials. */
public class LlmAuthException extends LlmException {
    public LlmAuthException(String message) {
        super(LlmErrorCode.LLM_AUTH_FAILED, message);
    }

    public LlmAuthException(String message, Throwable cause) {
        super(LlmErrorCode.LLM_AUTH_FAILED, message, cause);
    }
}
