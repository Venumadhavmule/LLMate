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
        return applyKeywordRules(t, text, keywordRules);
    }

    /** A prompt containing a keyword of a tier's rule is at least that tier (LiteLLM {@code KeywordTierRule}). */
    static Tier applyKeywordRules(Tier t, String text, Map<String, List<String>> keywordRules) {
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

    // ───── LiteLLM's weighted float scorer (classifier_type heuristic) ─────

    private static final List<String> W_CODE = List.of("function", "class", "def", "const", "let", "var", "import",
            "export", "return", "async", "await", "try", "catch", "exception", "error", "debug", "api", "endpoint",
            "request", "response", "database", "sql", "query", "schema", "algorithm", "implement", "refactor",
            "optimize", "python", "javascript", "typescript", "java", "rust", "golang", "react", "vue", "angular",
            "node", "docker", "kubernetes", "git", "commit", "merge", "branch", "pull request");
    private static final List<String> W_REASONING = List.of("step by step", "think through", "let's think",
            "reason through", "analyze this", "break down", "explain your reasoning", "show your work",
            "chain of thought", "think carefully", "consider all", "evaluate", "pros and cons", "compare and contrast",
            "weigh the options", "logical", "deduce", "infer", "conclude");
    private static final List<String> W_TECHNICAL = List.of("architecture", "distributed", "scalable", "microservice",
            "machine learning", "neural network", "deep learning", "encryption", "authentication", "authorization",
            "performance", "latency", "throughput", "benchmark", "concurrency", "parallel", "threading", "memory",
            "cpu", "gpu", "optimization", "protocol", "tcp", "http", "grpc", "websocket", "container", "orchestration");
    private static final List<String> W_SIMPLE = List.of("what is", "what's", "define", "definition of", "who is",
            "who was", "when did", "when was", "where is", "where was", "how many", "how much", "yes or no",
            "true or false", "simple", "brief", "short", "quick", "hello", "hi", "hey", "thanks", "thank you",
            "goodbye", "bye", "okay");
    private static final Map<String, Double> W_WEIGHTS = Map.of("tokenCount", 0.10, "codePresence", 0.30,
            "reasoningMarkers", 0.25, "technicalTerms", 0.25, "simpleIndicators", 0.05, "multiStepPatterns", 0.03,
            "questionComplexity", 0.02);
    private static final java.util.regex.Pattern[] MULTI_STEP = {
            java.util.regex.Pattern.compile("first.*?then", java.util.regex.Pattern.CASE_INSENSITIVE),
            java.util.regex.Pattern.compile("step\\s*\\d", java.util.regex.Pattern.CASE_INSENSITIVE),
            java.util.regex.Pattern.compile("\\d+\\.\\s"),
            java.util.regex.Pattern.compile("[a-z]\\)\\s", java.util.regex.Pattern.CASE_INSENSITIVE)};

    /**
     * Settings of the weighted scorer: keyword lists by dimension ({@code code}, {@code reasoning}, {@code technical},
     * {@code simple}), dimension weights (LiteLLM names, e.g. {@code codePresence}), score boundaries
     * ({@code simple-medium} 0.15, {@code medium-complex} 0.35, {@code complex-reasoning} 0.60: the score below which a
     * prompt is in the lower tier) and the floor of the reasoning override. A missing entry keeps LiteLLM's default.
     */
    public record Weighted(Map<String, List<String>> keywords, Map<String, Double> weights,
                           Map<String, Double> boundaries, Double reasoningOverrideMinScore) {
        public static final Weighted DEFAULT = new Weighted(Map.of(), Map.of(), Map.of(), null);

        public Weighted {
            keywords = keywords == null ? Map.of() : keywords;
            weights = weights == null ? Map.of() : weights;
            boundaries = boundaries == null ? Map.of() : boundaries;
        }

        double boundary(String name, double dflt) {
            return boundaries.getOrDefault(name, dflt);
        }

        double weight(String dim) {
            return weights.getOrDefault(dim, W_WEIGHTS.get(dim));
        }

        List<String> words(String dim, List<String> dflt) {
            List<String> l = keywords.get(dim);
            if (l == null) {
                return dflt;
            }
            List<String> clean = l.stream().filter(k -> k != null && !k.isBlank()).map(k -> k.toLowerCase(Locale.ROOT)).toList();
            return clean.isEmpty() ? dflt : clean;
        }
    }

    /** Result of the weighted scorer: the weighted sum and the number of reasoning keywords found. */
    record WeightedScore(double score, int reasoningMatches, boolean fired) { }

    /** A single word matches on word boundaries ("api" not in "capital"); a phrase matches as a substring. */
    private static boolean keywordMatches(String text, String keyword) {
        if (keyword.indexOf(' ') >= 0) {
            return text.contains(keyword);
        }
        int from = 0;
        while ((from = text.indexOf(keyword, from)) >= 0) {
            int end = from + keyword.length();
            boolean startOk = from == 0 || !isWord(text.charAt(from - 1));
            boolean endOk = end == text.length() || !isWord(text.charAt(end));
            if (startOk && endOk) {
                return true;
            }
            from++;
        }
        return false;
    }

    private static boolean isWord(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static double keywordScore(String text, List<String> words, int low, int high, double sLow, double sHigh,
            int[] count) {
        int n = 0;
        for (String w : words) {
            if (keywordMatches(text, w)) {
                n++;
            }
        }
        if (count != null) {
            count[0] = n;
        }
        return n < low ? 0 : n >= high ? sHigh : sLow;
    }

    /** LiteLLM {@code _score_and_classify}: seven dimensions, each in [-1, 1], times its weight, summed. */
    static WeightedScore weightedScore(String prompt, Weighted w) {
        String text = prompt == null ? "" : prompt;
        String t = text.toLowerCase(Locale.ROOT);
        int tokens = t.length() / 4;
        double tokenCount = tokens < 15 ? -1.0 : tokens > 400 ? 1.0 : 0;
        int[] reasoningCount = new int[1];
        double code = keywordScore(t, w.words("code", W_CODE), 1, 2, 0.5, 1.0, null);
        double reasoning = keywordScore(t, w.words("reasoning", W_REASONING), 1, 2, 0.7, 1.0, reasoningCount);
        double technical = keywordScore(t, w.words("technical", W_TECHNICAL), 2, 4, 0.5, 1.0, null);
        double simple = keywordScore(t, w.words("simple", W_SIMPLE), 1, 2, -1.0, -1.0, null);
        double multi = 0;
        for (java.util.regex.Pattern p : MULTI_STEP) {
            if (p.matcher(t).find()) {
                multi = 0.5;
                break;
            }
        }
        double questions = text.chars().filter(c -> c == '?').count() > 3 ? 0.5 : 0;
        double sum = tokenCount * w.weight("tokenCount") + code * w.weight("codePresence")
                + reasoning * w.weight("reasoningMarkers") + technical * w.weight("technicalTerms")
                + simple * w.weight("simpleIndicators") + multi * w.weight("multiStepPatterns")
                + questions * w.weight("questionComplexity");
        boolean fired = tokenCount != 0 || code != 0 || reasoning != 0 || technical != 0 || simple != 0 || multi != 0
                || questions != 0;
        return new WeightedScore(sum, reasoningCount[0], fired);
    }

    /** The local verdict of the weighted scorer: the tier, the score, and whether any dimension fired at all. */
    public record Local(Tier tier, double score, boolean fired) { }

    /** Tier of the weighted scorer, then the keyword rules (LiteLLM {@code classifier_type: heuristic}). */
    public static Tier classifyWeighted(String prompt, Weighted w, Map<String, List<String>> keywordRules) {
        return classifyLocal(prompt, w, keywordRules).tier();
    }

    /** As {@link #classifyWeighted} with the score and the "a dimension fired" fact the LLM-gating modes need. */
    public static Local classifyLocal(String prompt, Weighted w, Map<String, List<String>> keywordRules) {
        WeightedScore ws = weightedScore(prompt, w);
        double simpleMedium = w.boundary("simple-medium", 0.15);
        double floor = w.reasoningOverrideMinScore() != null ? w.reasoningOverrideMinScore() : simpleMedium;
        Tier t;
        if (ws.reasoningMatches() >= 2 && ws.score() >= floor) {
            t = Tier.REASONING; // the reasoning override: two reasoning markers promote a request the score calls simple
        } else if (ws.score() < simpleMedium) {
            t = Tier.SIMPLE;
        } else if (ws.score() < w.boundary("medium-complex", 0.35)) {
            t = Tier.MEDIUM;
        } else if (ws.score() < w.boundary("complex-reasoning", 0.60)) {
            t = Tier.COMPLEX;
        } else {
            t = Tier.REASONING;
        }
        return new Local(applyKeywordRules(t, prompt, keywordRules), ws.score(), ws.fired());
    }

    /**
     * {@code heuristic_first}: the local tier stands (no classifier call) when a dimension fired, no image is
     * attached, and the tier is at or below {@code maxTier}. A null {@code maxTier} never short-circuits.
     */
    public static boolean decidedCheaply(Local local, Tier maxTier, boolean hasImages) {
        return maxTier != null && local.fired() && !hasImages && local.tier().ordinal() <= maxTier.ordinal();
    }

    /**
     * {@code hybrid}: the local tier stands when a dimension fired, no image is attached, and the score is further than
     * {@code margin} from every boundary, at any tier. A null {@code margin} never short-circuits.
     */
    public static boolean decidedByMargin(Local local, Weighted w, Double margin, boolean hasImages) {
        if (margin == null || !local.fired() || hasImages) {
            return false;
        }
        for (double b : new double[] {w.boundary("simple-medium", 0.15), w.boundary("medium-complex", 0.35),
                w.boundary("complex-reasoning", 0.60)}) {
            if (Math.abs(local.score() - b) <= margin) {
                return false;
            }
        }
        return true;
    }

    // ───── stall detector (LiteLLM stall_detector.py) ─────

    /**
     * Whether the task looks stuck: the newest tool call of the assistant repeats at least {@code repeatThreshold} times
     * across the last {@code window} calls. LLMate's tool results carry no error flag, so (as for LiteLLM's chat
     * completions surface) a call is judged on repetition alone.
     */
    public static boolean stalled(List<LlmMessage> messages, int window, int repeatThreshold) {
        if (messages == null || repeatThreshold <= 0) {
            return false;
        }
        List<String> recent = new java.util.ArrayList<>();
        for (int i = messages.size() - 1; i >= 0 && recent.size() < window; i--) {
            LlmMessage m = messages.get(i);
            if (m.getRole() != MessageRole.ASSISTANT || m.getToolCalls() == null) {
                continue;
            }
            for (int j = m.getToolCalls().size() - 1; j >= 0 && recent.size() < window; j--) {
                var c = m.getToolCalls().get(j);
                recent.add(c.name() + "\u0000" + canonicalArguments(c.arguments()));
            }
        }
        if (recent.size() < repeatThreshold) {
            return false;
        }
        String newest = recent.get(0);
        return recent.stream().filter(newest::equals).count() >= repeatThreshold;
    }

    private static String canonicalArguments(String raw) {
        if (raw == null) {
            return "";
        }
        try {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper()
                    .configure(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
            return mapper.writeValueAsString(mapper.readValue(raw, Object.class));
        } catch (Exception e) {
            return raw;
        }
    }

    /** The next higher tier that has a configured model, else {@code tier} itself (never above the top configured). */
    public static Tier escalate(Tier tier, Map<String, String> tiers) {
        for (int i = tier.ordinal() + 1; i < Tier.values().length; i++) {
            String v = tiers.get(Tier.values()[i].name().toLowerCase(Locale.ROOT));
            if (v != null && !v.isBlank()) {
                return Tier.values()[i];
            }
        }
        return tier;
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
