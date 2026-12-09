package com.llmate.routing.tokenizer;

import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The tokenizer in use for the process: the provider named by {@code llmate.routing.tokenizer-provider}, else the first
 * {@link ServiceLoader} one, asked per model and cached. Static because the prompt estimate is a static function.
 * With no {@code llmate.routing.tokenizers} entry nothing is loaded and every model keeps its estimate.
 */
public final class Tokenizers {

    private static final Logger log = LoggerFactory.getLogger(Tokenizers.class);

    private static volatile TokenizerProvider provider;
    private static volatile Map<String, String> families = Map.of();
    private static final Map<String, Optional<TextTokenizer>> CACHE = new ConcurrentHashMap<>();

    private Tokenizers() {
    }

    /** Sets the configuration; a bad provider class fails here (at startup), not at the first request. */
    public static synchronized void configure(Map<String, String> tokenizerFamilies, String providerClass) {
        families = tokenizerFamilies == null ? Map.of() : Map.copyOf(tokenizerFamilies);
        provider = providerClass == null || providerClass.isBlank() ? loadDefault() : instantiate(providerClass.trim());
        CACHE.clear();
    }

    private static TokenizerProvider loadDefault() {
        for (TokenizerProvider p : ServiceLoader.load(TokenizerProvider.class)) {
            return p;
        }
        return null;
    }

    private static TokenizerProvider instantiate(String className) {
        try {
            Class<?> c = Class.forName(className, true, Thread.currentThread().getContextClassLoader());
            return (TokenizerProvider) c.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | ClassCastException e) {
            throw new IllegalStateException("llmate.routing.tokenizer-provider: cannot use '" + className
                    + "' (needs a public no-argument TokenizerProvider class)", e);
        }
    }

    /** The tokenizer for {@code model}, or null when none is configured for it. */
    public static TextTokenizer forModel(String model) {
        if (model == null || families.isEmpty()) {
            return null;
        }
        TokenizerProvider p = provider;
        if (p == null) {
            return null;
        }
        return CACHE.computeIfAbsent(model, m -> {
            try {
                return Optional.ofNullable(p.tokenizerFor(m, families));
            } catch (RuntimeException | LinkageError e) {
                log.warn("LLMate: no tokenizer for '{}' ({}); using the estimate", m, e.toString());
                return Optional.empty();
            }
        }).orElse(null);
    }
}
