package com.llmate.routing;

import com.llmate.routing.AdaptiveBandit.RequestType;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Request-type classifier and conversation signal detectors of the adaptive router (LiteLLM
 * {@code adaptive_router/classifier.py} and {@code signals.py}). Regex and token-overlap heuristics, biased to English
 * like LiteLLM's. Everything here is pure; {@link Session} is the small rolling state of one conversation.
 */
public final class AdaptiveSignals {

    static final double MISALIGNMENT_JACCARD_THRESHOLD = 0.45;
    static final double STAGNATION_JACCARD_NEAR_DUP = 0.50;
    static final int LOOP_REPEAT_THRESHOLD = 3;
    static final int TOOL_CALL_HISTORY_MAX = 20;
    /** Turns before the clean-credit (satisfaction, alpha += 1) can fire. */
    static final int MIN_TURNS_FOR_CLEAN_CREDIT = 3;

    private AdaptiveSignals() {
    }

    // ---- classifier ------------------------------------------------------

    private record Rule(Pattern pattern, RequestType type) {
    }

    private static Pattern re(String regex) {
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS);
    }

    private static final List<Rule> RULES = List.of(
            new Rule(re("\\b(write|create|generate|implement|build)\\s+(?:a |an |the |me )?(?:python|javascript|typescript|java|rust|go|c\\+\\+|sql|bash|shell)\\b"), RequestType.CODE_GENERATION),
            new Rule(re("\\b(write|create|implement|build)\\b(?:\\s+\\w+){0,4}?\\s+(function|class|method|script|program|api|endpoint|microservice)\\b"), RequestType.CODE_GENERATION),
            new Rule(re("\\b(explain|describe|understand|walk me through|what does)\\b.*\\b(code|function|method|class|algorithm|snippet)\\b"), RequestType.CODE_UNDERSTANDING),
            new Rule(re("\\b(debug|fix|why (?:is|does|isn't)|what.s wrong|trace)\\b.*\\b(error|bug|exception|stacktrace|stack trace|traceback)\\b"), RequestType.CODE_UNDERSTANDING),
            new Rule(re("\\b(review|critique)\\s+(?:this |my |the )?(?:code|pr|pull request|diff|patch)\\b"), RequestType.CODE_UNDERSTANDING),
            new Rule(re("\\b(design|architect|plan|architecture)\\b.*\\b(system|service|api|database|schema|module|microservice)\\b"), RequestType.TECHNICAL_DESIGN),
            new Rule(re("\\b(should i (?:use|choose|pick)|tradeoffs? between|compare)\\b.*\\b(library|framework|language|database|protocol|postgres|postgresql|mongodb|dynamodb|mysql|redis|kafka|sql|nosql)\\b"), RequestType.TECHNICAL_DESIGN),
            new Rule(re("\\bhow (?:should|do) i (?:design|structure|organize|model)\\b"), RequestType.TECHNICAL_DESIGN),
            new Rule(re("\\b(solve|compute|calculate|prove|derive)\\b.*\\b(equation|integral|derivative|theorem|proof|problem)\\b"), RequestType.ANALYTICAL_REASONING),
            new Rule(re("\\b(if .+ then|given .+ find|suppose|assume)\\b"), RequestType.ANALYTICAL_REASONING),
            new Rule(re("\\b(probability|statistics|combinatorics|optimization problem)\\b"), RequestType.ANALYTICAL_REASONING),
            new Rule(re("\\b(write|draft|compose|rewrite|edit|proofread|polish)\\b.*\\b(email|essay|blog|post|article|letter|memo|copy|paragraph|sentence)\\b"), RequestType.WRITING),
            new Rule(re("\\b(make (?:this|it)|help me)\\s+(?:more |less )?(?:concise|formal|casual|professional|persuasive)\\b"), RequestType.WRITING),
            new Rule(re("^\\s*(who|what|when|where|which)\\s+(?:is|was|were|are)\\b"), RequestType.FACTUAL_LOOKUP),
            new Rule(re("^\\s*(define|definition of|meaning of)\\b"), RequestType.FACTUAL_LOOKUP),
            new Rule(re("^\\s*how (?:do you spell|to spell|many .* are there|tall is)\\b"), RequestType.FACTUAL_LOOKUP));

    /** The first rule that matches the first 2 000 characters; {@link RequestType#GENERAL} when none does or the text is blank. */
    public static RequestType classify(String text) {
        if (text == null || text.isBlank()) {
            return RequestType.GENERAL;
        }
        String t = text.length() > 2000 ? text.substring(0, 2000) : text;
        for (Rule r : RULES) {
            if (r.pattern().matcher(t).find()) {
                return r.type();
            }
        }
        return RequestType.GENERAL;
    }

    // ---- signals ---------------------------------------------------------

    /** Which signals fired on one turn (0 or 1 each, summed over detectors). */
    public record Delta(int misalignment, int stagnation, int disengagement, int satisfaction, int failure, int loop, int exhaustion) {
        public boolean anyFired() {
            return misalignment + stagnation + disengagement + satisfaction + failure + loop + exhaustion > 0;
        }

        /** Bandit update: satisfaction is a success; misalignment, stagnation, disengagement, failure a failure; a loop half of one. Exhaustion counts for neither. */
        public double deltaAlpha() {
            return satisfaction;
        }

        public double deltaBeta() {
            return misalignment + stagnation + disengagement + failure + 0.5 * loop;
        }
    }

    /** One turn of input: assistant/user text, tool calls ({@code name}, {@code arguments}, or OpenAI {@code function}) and results ({@code is_error}, {@code content}). */
    public record Turn(String userContent, String assistantContent, List<Map<String, Object>> toolCalls,
                       List<Map<String, Object>> toolResults, Integer responseStatus) {
        public Turn {
            toolCalls = toolCalls == null ? List.of() : toolCalls;
            toolResults = toolResults == null ? List.of() : toolResults;
        }
    }

    /** Rolling state of one conversation; O(1) work per turn. */
    public static final class Session {
        final String model;
        final RequestType type;
        String lastUser;
        String lastAssistant;
        List<String> toolCallHistory = new ArrayList<>();
        int turnCount;
        boolean cleanCreditAwarded;

        public Session(String model, RequestType type) {
            this.model = model;
            this.type = type;
        }

        public String model() {
            return model;
        }

        /** Carries the conversation text and counters over when the router changes model mid-session. */
        void inherit(Session other) {
            lastUser = other.lastUser;
            lastAssistant = other.lastAssistant;
            toolCallHistory = new ArrayList<>(other.toolCallHistory);
            turnCount = other.turnCount;
            cleanCreditAwarded = other.cleanCreditAwarded;
        }

        public RequestType type() {
            return type;
        }

        public int turnCount() {
            return turnCount;
        }

        /** Detects the signals of {@code turn}, advances the state and returns the delta. */
        public Delta apply(Turn turn) {
            boolean allowSatisfaction = !cleanCreditAwarded && turnCount + 1 >= MIN_TURNS_FOR_CLEAN_CREDIT;
            Delta d = new Delta(
                    misalignment(lastUser, turn.userContent()) ? 1 : 0,
                    stagnation(lastAssistant, turn.assistantContent()) ? 1 : 0,
                    disengagement(turn.userContent()) ? 1 : 0,
                    allowSatisfaction && satisfaction(turn.userContent()) ? 1 : 0,
                    failure(turn.toolResults()) ? 1 : 0,
                    loop(toolCallHistory, turn.toolCalls()) ? 1 : 0,
                    exhaustion(turn.responseStatus(), turn.toolResults()) ? 1 : 0);
            if (d.satisfaction() > 0) {
                cleanCreditAwarded = true;
            }
            if (turn.userContent() != null && !turn.userContent().isEmpty()) {
                lastUser = turn.userContent();
            }
            if (turn.assistantContent() != null && !turn.assistantContent().isEmpty()) {
                lastAssistant = turn.assistantContent();
            }
            for (Map<String, Object> c : turn.toolCalls()) {
                toolCallHistory.add(signature(c));
            }
            if (toolCallHistory.size() > TOOL_CALL_HISTORY_MAX) {
                toolCallHistory = new ArrayList<>(toolCallHistory.subList(toolCallHistory.size() - TOOL_CALL_HISTORY_MAX, toolCallHistory.size()));
            }
            turnCount++;
            return d;
        }
    }

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9]+");

    static Set<String> tokens(String text) {
        Set<String> out = new HashSet<>();
        if (text == null) {
            return out;
        }
        Matcher m = TOKEN.matcher(text);
        while (m.find()) {
            out.add(m.group().toLowerCase(Locale.ROOT));
        }
        return out;
    }

    static double jaccard(Set<String> a, Set<String> b) {
        Set<String> union = new HashSet<>(a);
        union.addAll(b);
        if (union.isEmpty()) {
            return 0.0;
        }
        Set<String> inter = new HashSet<>(a);
        inter.retainAll(b);
        return (double) inter.size() / union.size();
    }

    private static final List<Pattern> DISENGAGEMENT = List.of(
            re("\\b(forget it|never mind|give up|talk to (?:a )?human|cancel)\\b"),
            re("\\b(this (?:isn'?t|is not) working|stop|abort)\\b"),
            re("\\bi'?ll do it (?:myself|manually)\\b"));
    private static final List<Pattern> SATISFACTION = List.of(
            re("\\b(that worked|that did it|works now|fixed it|solved it|nice)\\b"),
            re("\\b(thanks|thank you|thx|appreciated|appreciate it)\\b"),
            re("\\b(perfect|great|excellent|exactly)\\b"));

    /** Consecutive user messages share some words but differ enough: the user rephrases. */
    static boolean misalignment(String prevUser, String currUser) {
        if (isEmpty(prevUser) || isEmpty(currUser)) {
            return false;
        }
        double j = jaccard(tokens(prevUser), tokens(currUser));
        return j > 0.0 && j < MISALIGNMENT_JACCARD_THRESHOLD;
    }

    /** Consecutive assistant messages are near duplicates. */
    static boolean stagnation(String prevAssistant, String currAssistant) {
        if (isEmpty(prevAssistant) || isEmpty(currAssistant)) {
            return false;
        }
        return jaccard(tokens(prevAssistant), tokens(currAssistant)) >= STAGNATION_JACCARD_NEAR_DUP;
    }

    static boolean disengagement(String user) {
        return !isEmpty(user) && DISENGAGEMENT.stream().anyMatch(p -> p.matcher(user).find());
    }

    static boolean satisfaction(String user) {
        return !isEmpty(user) && SATISFACTION.stream().anyMatch(p -> p.matcher(user).find());
    }

    /** A tool result explicitly flagged as an error; empty output is not a failure. */
    static boolean failure(List<Map<String, Object>> toolResults) {
        for (Map<String, Object> r : toolResults) {
            Object e = r.get("is_error");
            if (e instanceof Boolean b ? b : e != null && !"false".equalsIgnoreCase(String.valueOf(e)) && !"0".equals(String.valueOf(e))) {
                return true;
            }
        }
        return false;
    }

    /** Stable signature of a tool call: name and the arguments sorted by key. */
    @SuppressWarnings("unchecked")
    static String signature(Map<String, Object> call) {
        Object fn = call.get("function");
        Map<String, Object> fnMap = fn instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        Object name = call.get("name") != null && !"".equals(call.get("name")) ? call.get("name") : fnMap.getOrDefault("name", "");
        Object args = call.get("arguments") != null ? call.get("arguments") : fnMap.getOrDefault("arguments", "");
        if (args instanceof Map<?, ?> am) {
            StringBuilder sb = new StringBuilder();
            new TreeMap<>((Map<String, Object>) am).forEach((k, v) -> sb.append(sb.length() == 0 ? "" : ",").append(k).append('=').append(v));
            return name + "(" + sb + ")";
        }
        return name + "(" + args + ")";
    }

    /** A new call repeats a recent one often enough that it would be the third. */
    static boolean loop(List<String> history, List<Map<String, Object>> newCalls) {
        for (Map<String, Object> c : newCalls) {
            if (java.util.Collections.frequency(history, signature(c)) >= LOOP_REPEAT_THRESHOLD - 1) {
                return true;
            }
        }
        return false;
    }

    private static final Set<Integer> EXHAUSTION_STATUSES = Set.of(408, 413, 429, 503, 504, 529);
    private static final List<String> EXHAUSTION_KEYWORDS = List.of("context length", "context window", "token limit", "rate limit", "too many requests", "timeout");

    static boolean exhaustion(Integer status, List<Map<String, Object>> toolResults) {
        if (status != null && EXHAUSTION_STATUSES.contains(status)) {
            return true;
        }
        for (Map<String, Object> r : toolResults) {
            String c = String.valueOf(r.getOrDefault("content", "")).toLowerCase(Locale.ROOT);
            if (EXHAUSTION_KEYWORDS.stream().anyMatch(c::contains)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }
}
