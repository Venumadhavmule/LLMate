package com.llmate.routing.tokenizer;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Default {@link TokenizerProvider}: Hugging Face {@code tokenizer.json} files through DJL
 * ({@code ai.djl.huggingface:tokenizers}, a native library fetched by DJL on first use). This is the only class that
 * reaches DJL, and only inside {@link Hf}, so the rest of the code does not depend on it and a missing or broken native
 * library only means "no tokenizer" (the estimate stays).
 */
public final class HuggingFaceTokenizerProvider implements TokenizerProvider {

    private static final Logger log = LoggerFactory.getLogger(HuggingFaceTokenizerProvider.class);
    /** One tokenizer per configured family (null once it failed to load, so the failure is not retried). */
    private final Map<String, java.util.Optional<TextTokenizer>> loaded = new ConcurrentHashMap<>();

    @Override
    public TextTokenizer tokenizerFor(String model, Map<String, String> families) {
        String family = familyOf(model, families);
        if (family == null) {
            return null;
        }
        return loaded.computeIfAbsent(family, f -> {
            try {
                return java.util.Optional.of(Hf.load(families.get(f)));
            } catch (Exception | LinkageError e) {
                log.warn("LLMate: cannot load the tokenizer '{}' for family '{}': {}", families.get(f), f, e.toString());
                return java.util.Optional.empty();
            }
        }).orElse(null);
    }

    /** The longest configured family that prefixes the model name (with or without its {@code provider/} part). */
    static String familyOf(String model, Map<String, String> families) {
        String m = model.toLowerCase(Locale.ROOT);
        String bare = m.substring(m.lastIndexOf('/') + 1);
        String best = null;
        for (String f : families.keySet()) {
            String k = f.toLowerCase(Locale.ROOT);
            if ((m.startsWith(k) || bare.startsWith(k)) && (best == null || k.length() > best.length())) {
                best = f;
            }
        }
        return best;
    }

    /** The DJL part: loaded only when a family is configured. */
    private static final class Hf implements TextTokenizer {
        private final ai.djl.huggingface.tokenizers.HuggingFaceTokenizer tokenizer;

        private Hf(ai.djl.huggingface.tokenizers.HuggingFaceTokenizer tokenizer) {
            this.tokenizer = tokenizer;
        }

        static TextTokenizer load(String source) throws Exception {
            String s = source.trim();
            if (s.startsWith("http://") || s.startsWith("https://")) {
                try (InputStream in = URI.create(s).toURL().openStream()) {
                    return new Hf(ai.djl.huggingface.tokenizers.HuggingFaceTokenizer.newInstance(in, Map.of()));
                }
            }
            return new Hf(ai.djl.huggingface.tokenizers.HuggingFaceTokenizer.newInstance(
                    Path.of(s.startsWith("file:") ? URI.create(s).getPath() : s)));
        }

        @Override
        public int count(String text) {
            return tokenizer.encode(text, false, false).getIds().length;
        }
    }
}
