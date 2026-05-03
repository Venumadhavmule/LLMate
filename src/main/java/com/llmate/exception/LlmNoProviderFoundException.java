package com.llmate.exception;

/** No registered adapter matched the requested provider + model combination. */
public class LlmNoProviderFoundException extends LlmException {

    public LlmNoProviderFoundException(String provider, String model) {
        super(LlmErrorCode.LLM_PROVIDER_NOT_FOUND, String.format(
                "No provider found for provider='%s' model='%s'. " +
                        "Check that the provider is enabled in application.properties " +
                        "and its API key is set correctly.",
                provider != null ? provider : "(none)",
                model != null ? model : "(none)"));
    }
}
