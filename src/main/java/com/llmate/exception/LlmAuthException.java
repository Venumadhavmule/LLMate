package com.llmate.exception;

/** Provider returned HTTP 401/403 — bad API key or insufficient permissions. */
public class LlmAuthException extends LlmProviderException {
    public LlmAuthException(String provider) {
        super(provider, "Authentication failed — check your API key in application.properties", 401);
    }
}
