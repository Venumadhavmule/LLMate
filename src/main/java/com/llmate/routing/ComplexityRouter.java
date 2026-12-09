package com.llmate.routing;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.MessageRole;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Local, deterministic complexity classifier (LiteLLM {@code complexity_router}): a request sent to the trigger
 * model name (default {@code auto}) is scored from its last user message and sent to the model of the matching
 * tier. No external call, so it costs microseconds.
 */
public final class ComplexityRouter {

    public enum Tier { SIMPLE, MEDIUM, COMPLEX, REASONING }

    private static final List<String> CODE = List.of("```", "def ", "function ", "class ", "select ", "import ", "stack trace", "exception");
    private static final List<String> REASONING = List.of("step by step", "prove", "derive", "trade-off", "tradeoff",
            "analyze", "analyse", "why does", "explain why", "optimi", "architecture");
    private static final List<String> SIMPLE = List.of("hello", "hi ", "thanks", "thank you", "what is", "define", "translate");

    private ComplexityRouter() { }

    /** Score of a prompt: higher is harder. */
    static int score(String text) {
        String t = text == null ? "" : text.toLowerCase(Locale.ROOT);
        int tokens = t.length() / 4;
        int s = tokens < 30 ? -1 : tokens > 2000 ? 2 : tokens > 400 ? 1 : 0;
        if (CODE.stream().anyMatch(t::contains)) {
            s += 1;
        }
        long reasoning = REASONING.stream().filter(t::contains).count();
        s += (int) Math.min(reasoning, 2) * 2;
        if (t.matches("(?s).*(^|\\n)\\s*(1[.)]|- ).*\\n\\s*(2[.)]|- ).*") || t.contains("first,") && t.contains("then")) {
            s += 1;
        }
        if (SIMPLE.stream().anyMatch(t::contains) && tokens < 60) {
            s -= 1;
        }
        return s;
    }

    public static Tier classify(String text) {
        int s = score(text);
        return s <= 0 ? Tier.SIMPLE : s <= 2 ? Tier.MEDIUM : s <= 4 ? Tier.COMPLEX : Tier.REASONING;
    }

    /** Text of the last user message ("" when none). */
    public static String lastUserText(LlmChatRequest request) {
        List<LlmMessage> m = request.getMessages();
        for (int i = m.size() - 1; i >= 0; i--) {
            if (m.get(i).getRole() == MessageRole.USER && m.get(i).getContent() != null) {
                return m.get(i).getContent();
            }
        }
        return "";
    }

    /**
     * The model name for {@code tier}: its own entry, else the nearest lower tier that is configured, else the
     * nearest higher one; null when no tier is configured. Keys are lower case tier names.
     */
    public static String modelFor(Tier tier, Map<String, String> tiers) {
        for (int i = tier.ordinal(); i >= 0; i--) {
            String v = tiers.get(Tier.values()[i].name().toLowerCase(Locale.ROOT));
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        for (int i = tier.ordinal() + 1; i < Tier.values().length; i++) {
            String v = tiers.get(Tier.values()[i].name().toLowerCase(Locale.ROOT));
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }
}
