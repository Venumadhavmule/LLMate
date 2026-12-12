package com.llmate.routing.tokenizer;

import java.util.Map;

/**
 * SPI that hands out a {@link TextTokenizer} for a model, so the gateway counts prompt tokens exactly (context-window
 * check, budgets, token limits) instead of estimating. The default implementation is found with
 * {@link java.util.ServiceLoader} ({@code META-INF/services/com.llmate.routing.tokenizer.TokenizerProvider}); the
 * property {@code llmate.routing.tokenizer-provider} names another implementation class (public, no-argument
 * constructor) that replaces it.
 */
public interface TokenizerProvider {

    /**
     * @param model    the model name as routed (may carry a {@code provider/} prefix)
     * @param families the property {@code llmate.routing.tokenizers}: model family prefix to a tokenizer source
     *                 (a path or an http(s) URL of a Hugging Face {@code tokenizer.json})
     * @return a tokenizer for the model, or {@code null} when this provider has none (the estimate is used)
     */
    TextTokenizer tokenizerFor(String model, Map<String, String> families);
}
