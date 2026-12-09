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

    /**
     * Per-dimension keyword lists ({@code code}, {@code reasoning}, {@code simple}) and integer weights
     * ({@code code} 1, {@code reasoning} 2 per match up to 2 matches, {@code multistep} 1, {@code simple} -1); a
     * missing or empty entry keeps the default.
     */
    public record Scoring(Map<String, List<String>> keywords, Map<String, Integer> weights) {
        static final Scoring DEFAULT = new Scoring(Map.of(), Map.of());

        public Scoring {
            keywords = keywords == null ? Map.of() : keywords;
            weights = weights == null ? Map.of() : weights;
        }

        List<String> words(String dim, List<String> dflt) {
            List<String> l = keywords.get(dim);
            if (l == null) {
                return dflt;
            }
            List<String> clean = l.stream().filter(k -> k != null && !k.isBlank()).map(k -> k.toLowerCase(Locale.ROOT)).toList();
            return clean.isEmpty() ? dflt : clean;
        }

        int weight(String dim, int dflt) {
            return weights.getOrDefault(dim, dflt);
        }
    }

    /** Score of a prompt: higher is harder. */
    static int score(String text) {
        return score(text, Scoring.DEFAULT);
    }

    static int score(String text, Scoring sc) {
        String t = text == null ? "" : text.toLowerCase(Locale.ROOT);
        int tokens = t.length() / 4;
        int s = tokens < 30 ? -1 : tokens > 2000 ? 2 : tokens > 400 ? 1 : 0;
        if (sc.words("code", CODE).stream().anyMatch(t::contains)) {
            s += sc.weight("code", 1);
        }
        long reasoning = sc.words("reasoning", REASONING).stream().filter(t::contains).count();
        s += (int) Math.min(reasoning, 2) * sc.weight("reasoning", 2);
        if (t.matches("(?s).*(^|\\n)\\s*(1[.)]|- ).*\\n\\s*(2[.)]|- ).*") || t.contains("first,") && t.contains("then")) {
            s += sc.weight("multistep", 1);
        }
        if (sc.words("simple", SIMPLE).stream().anyMatch(t::contains) && tokens < 60) {
            s += sc.weight("simple", -1);
        }
        return s;
    }

    public static Tier classify(String text) {
        return classify(text, Map.of(), Map.of());
    }

    /**
     * As {@link #classify(String)} with {@code boundaries} ({@code simple-medium}, {@code medium-complex},
     * {@code complex-reasoning}: the highest score of the lower tier) and {@code keywordRules} (tier name to keywords;
     * a prompt containing one is at least that tier).
     */
    public static Tier classify(String text, Map<String, Integer> boundaries, Map<String, List<String>> keywordRules) {
        return classify(text, boundaries, keywordRules, Scoring.DEFAULT);
    }

    /** As above, with configurable scoring keywords and weights. */
    public static Tier classify(String text, Map<String, Integer> boundaries, Map<String, List<String>> keywordRules, Scoring scoring) {
        int s = score(text, scoring);
        Tier t = s <= boundaries.getOrDefault("simple-medium", 0) ? Tier.SIMPLE
                : s <= boundaries.getOrDefault("medium-complex", 2) ? Tier.MEDIUM
                : s <= boundaries.getOrDefault("complex-reasoning", 4) ? Tier.COMPLEX : Tier.REASONING;
        String lower = text == null ? "" : text.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, List<String>> r : keywordRules.entrySet()) {
            for (Tier candidate : Tier.values()) {
                if (candidate.name().equalsIgnoreCase(r.getKey()) && candidate.ordinal() > t.ordinal()
                        && r.getValue().stream().anyMatch(k -> k != null && !k.isBlank() && lower.contains(k.toLowerCase(Locale.ROOT)))) {
                    t = candidate;
                }
            }
        }
        return t;
    }

    /** First tier name found in an LLM answer (case-insensitive), or null. */
    public static Tier parseTier(String answer) {
        if (answer == null) {
            return null;
        }
        String a = answer.toLowerCase(Locale.ROOT);
        Tier best = null;
        int at = Integer.MAX_VALUE;
        for (Tier t : Tier.values()) {
            int i = a.indexOf(t.name().toLowerCase(Locale.ROOT));
            if (i >= 0 && i < at) {
                best = t;
                at = i;
            }
        }
        return best;
    }

    /** The last {@code n} user messages, oldest first, joined by a line break. */
    public static String lastUserTexts(LlmChatRequest request, int n) {
        java.util.ArrayDeque<String> out = new java.util.ArrayDeque<>();
        List<LlmMessage> m = request.getMessages();
        for (int i = m.size() - 1; i >= 0 && out.size() < n; i--) {
            if (m.get(i).getRole() == MessageRole.USER && m.get(i).getContent() != null) {
                out.addFirst(m.get(i).getContent());
            }
        }
        return String.join("\n", out);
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
