package com.llmate.routing;

import com.llmate.exception.LlmFailureKind;
import com.llmate.exception.LlmProviderException;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;

import java.util.Map;

/**
 * Pre-call context-window filter (LiteLLM {@code pre_call_checks}). The prompt size is estimated
 * (chars / 4), so a target is rejected only when the estimate exceeds {@code window x tolerance}.
 * Raises a typed CONTEXT_WINDOW_EXCEEDED failure, which the context-window fallback chain handles.
 */
public final class ContextWindowCheck {

    private final Map<String, Integer> windows;
    private final double tolerance;
    private final ModelCatalog catalog;

    public ContextWindowCheck(Map<String, Integer> windows, double tolerance) {
        this(windows, tolerance, ModelCatalog.empty());
    }

    public ContextWindowCheck(Map<String, Integer> windows, double tolerance, ModelCatalog catalog) {
        this.windows = windows != null ? windows : Map.of();
        this.tolerance = tolerance;
        this.catalog = catalog != null ? catalog : ModelCatalog.empty();
    }

    /**
     * Token estimate without a tokenizer: ASCII text counts chars / 4, every non-ASCII code point (CJK, emoji,
     * accents-heavy scripts) counts one token, plus the chat framing OpenAI-family models add (4 per message,
     * 3 to prime the reply). Still an estimate: callers apply the tolerance factor.
     */
    public static int estimateTokens(LlmChatRequest r) {
        return heuristic(r);
    }

    private static final com.knuddels.jtokkit.api.EncodingRegistry ENCODINGS = com.knuddels.jtokkit.Encodings.newLazyEncodingRegistry();
    /** OpenAI "low detail" cost of an image part, the least a vision prompt can cost. */
    private static final int IMAGE_TOKENS = 85;

    /**
     * Text of a token-id array as sent in OpenAI's embeddings {@code input}: decoded with the BPE vocabulary of
     * {@code model} (provider prefix ignored), cl100k for models jtokkit does not know (what OpenAI embeddings use).
     */
    public static String decodeTokens(java.util.List<Integer> ids, String model) {
        String m = model == null ? "" : model.substring(model.lastIndexOf('/') + 1);
        var enc = ENCODINGS.getEncodingForModel(m).orElseGet(() -> ENCODINGS.getEncoding(com.knuddels.jtokkit.api.EncodingType.CL100K_BASE));
        var list = new com.knuddels.jtokkit.api.IntArrayList(ids.size());
        ids.forEach(list::add);
        return enc.decode(list);
    }

    /** True for model names of the OpenAI family, whose BPE vocabularies jtokkit knows. */
    static boolean openAiFamily(String model) {
        if (model == null) {
            return false;
        }
        String m = model.toLowerCase(java.util.Locale.ROOT);
        return m.startsWith("gpt-") || m.startsWith("chatgpt") || m.matches("o[1-9].*") || m.startsWith("text-embedding-");
    }

    /**
     * Prompt size for {@code model}: exact BPE count (jtokkit, cl100k / o200k) for OpenAI-family models, else the
     * heuristic. Both add tool definitions (as JSON) and a fixed cost per image part.
     */
    public static int estimateTokens(LlmChatRequest r, String model) {
        var custom = com.llmate.routing.tokenizer.Tokenizers.forModel(model);
        if (custom != null) {
            return counted(r, custom);
        }
        if (!openAiFamily(model)) {
            return heuristic(r);
        }
        var enc = ENCODINGS.getEncodingForModel(model).orElseGet(() -> ENCODINGS.getEncoding(
                model.toLowerCase(java.util.Locale.ROOT).matches("gpt-3.5.*|gpt-4(-\\d.*|-turbo.*)?|text-embedding-.*")
                        ? com.knuddels.jtokkit.api.EncodingType.CL100K_BASE : com.knuddels.jtokkit.api.EncodingType.O200K_BASE));
        long n = 0;
        long messages = 0;
        for (LlmMessage m : r.getMessages()) {
            messages++;
            if (m.getContent() != null) {
                n += enc.countTokensOrdinary(m.getContent());
            }
        }
        n += messages > 0 ? messages * 4 + 3 : 0;
        n += extras(r, true, enc::countTokensOrdinary);
        return (int) Math.min(Integer.MAX_VALUE, n);
    }

    /** Exact count with a configured {@link com.llmate.routing.tokenizer.TextTokenizer} (Hugging Face by default). */
    private static int counted(LlmChatRequest r, com.llmate.routing.tokenizer.TextTokenizer tok) {
        long n = 0;
        long messages = 0;
        for (LlmMessage m : r.getMessages()) {
            messages++;
            if (m.getContent() != null) {
                n += tok.count(m.getContent());
            }
        }
        n += messages > 0 ? messages * 4 + 3 : 0;
        n += extras(r, true, tok::count);
        return (int) Math.min(Integer.MAX_VALUE, n);
    }

    private static long extras(LlmChatRequest r, boolean exact, java.util.function.ToIntFunction<String> count) {
        long n = 0;
        for (LlmMessage m : r.getMessages()) {
            if (m.hasImages()) {
                n += (long) IMAGE_TOKENS * m.getImages().size();
            }
        }
        if (r.getTools() != null && !r.getTools().isEmpty()) {
            String json = String.valueOf(r.getTools());
            n += exact ? count.applyAsInt(json) : json.length() / 4;
        }
        return n;
    }

    private static int heuristic(LlmChatRequest r) {
        long ascii = 0;
        long other = 0;
        long messages = 0;
        for (LlmMessage m : r.getMessages()) {
            messages++;
            String c = m.getContent();
            if (c == null) {
                continue;
            }
            for (int i = 0; i < c.length(); ) {
                int cp = c.codePointAt(i);
                i += Character.charCount(cp);
                if (cp < 128) {
                    ascii++;
                } else {
                    other++;
                }
            }
        }
        long framing = messages > 0 ? messages * 4 + 3 : 0;
        return (int) Math.min(Integer.MAX_VALUE, ascii / 4 + other + framing + extras(r, false, null));
    }

    /** Window of the target, from {@code provider/model} first then the bare model; null if unknown. */
    Integer windowOf(String provider, String model) {
        Integer w = windows.get(provider + "/" + model);
        if (w == null) {
            w = windows.get(model);
        }
        return w != null ? w : catalog.find(provider, model).map(ModelCatalog.Info::maxInputTokens).orElse(null);
    }

    /** @throws LlmProviderException CONTEXT_WINDOW_EXCEEDED when the prompt cannot fit */
    public void check(LlmChatRequest routed, String provider, String model) {
        check(routed, provider, model, null);
    }

    /** As above; {@code deploymentWindow} (nullable, the deployment's own {@code max-input-tokens}) wins over every table. */
    public void check(LlmChatRequest routed, String provider, String model, Integer deploymentWindow) {
        if (tolerance <= 0 || model == null
                || (deploymentWindow == null && windows.isEmpty() && catalog.size() == 0)) {
            return;
        }
        Integer window = deploymentWindow != null ? deploymentWindow : windowOf(provider, model);
        if (window == null || window <= 0) {
            return;
        }
        int estimate = estimateTokens(routed, model);
        // an exact count (jtokkit, OpenAI family) needs no wide margin: the tolerance is at most 1.1 for it
        double tol = openAiFamily(model) || com.llmate.routing.tokenizer.Tokenizers.forModel(model) != null
                ? Math.min(tolerance, 1.1) : tolerance;
        if (estimate > window * tol) {
            throw new LlmProviderException(provider, "HTTP 400: prompt of about " + estimate
                    + " tokens exceeds the context window of " + provider + "/" + model + " (" + window + ")",
                    400, LlmFailureKind.CONTEXT_WINDOW_EXCEEDED, null, null);
        }
    }
}
