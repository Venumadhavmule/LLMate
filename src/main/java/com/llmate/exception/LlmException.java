package com.llmate.exception;

/**
 * Base exception for all LLMate errors.
 * All provider, routing, and gateway errors extend this class.
 */
public class LlmException extends RuntimeException {
    public LlmException(String message)                  { super(message); }
    public LlmException(String message, Throwable cause) { super(message, cause); }
}
