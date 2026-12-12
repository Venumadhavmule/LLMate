package com.llmate.routing;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.model.MessageRole;
import com.llmate.routing.AdaptiveBandit.Cell;
import com.llmate.routing.AdaptiveBandit.RequestType;
import com.llmate.routing.AdaptiveSignals.Turn;
import com.llmate.store.SharedStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.random.RandomGenerator;

/**
 * One adaptive router (LiteLLM {@code adaptive_router/adaptive_router.py}, v0). Per request: the conversation's signals so
 * far train the model that served the previous turn; then every eligible model (quality tier at least the request's
 * {@code min_quality_tier}) is Thompson-sampled in the cell of the conversation's request type, and the best
 * quality / cost score is the target. The conversation is the request's {@code session_id}, else a hash of the tenant and
 * the first user message. Without any user message, or with no eligible model, the default model is used.
 */
public final class AdaptiveRouter {

    private static final Logger log = LoggerFactory.getLogger(AdaptiveRouter.class);
    public static final String MIN_QUALITY_TIER_OPTION = "min_quality_tier";

    /** A candidate model: its tier, declared strengths and input price per million tokens. */
    public record Candidate(String model, int tier, List<RequestType> strengths, double cost) {
    }

    private final String name;
    private final String defaultModel;
    private final double qualityWeight;
    private final double costWeight;
    private final Map<String, Candidate> candidates = new LinkedHashMap<>();
    private final AdaptiveSessions sessions;
    private final AdaptiveCells cells;
    private final RandomGenerator rng;

    public AdaptiveRouter(String name, String defaultModel, double qualityWeight, double costWeight, List<Candidate> candidates,
                          SharedStore store, RandomGenerator rng, LongSupplier nowMs) {
        this.name = name;
        this.defaultModel = defaultModel;
        this.qualityWeight = qualityWeight;
        this.costWeight = costWeight;
        candidates.forEach(c -> this.candidates.put(c.model(), c));
        this.sessions = new AdaptiveSessions(1024, Duration.ofHours(24), nowMs);
        this.cells = new AdaptiveCells(name, store, Duration.ofSeconds(10), nowMs);
        this.rng = rng;
    }

    public String name() {
        return name;
    }

    private Cell prior(Candidate c, RequestType type) {
        return AdaptiveBandit.initialCell(c.tier(), c.strengths(), type);
    }

    /** The routed model name for {@code request}; may be null when there is nothing to choose from and no default. */
    public synchronized String route(LlmChatRequest request) {
        List<LlmMessage> msgs = request.getMessages() == null ? List.of() : request.getMessages();
        String first = null;
        for (LlmMessage m : msgs) {
            if (m.getRole() == MessageRole.USER && m.getContent() != null) {
                first = m.getContent();
                break;
            }
        }
        if (first == null) {
            return defaultModel;
        }
        String sid = sessionKey(request, first);
        RequestType type = AdaptiveSignals.classify(first);

        credit(sid, msgs);

        int minTier = minTier(request);
        Map<String, Cell> eligible = new LinkedHashMap<>();
        Map<String, Double> costs = new HashMap<>();
        for (Candidate c : candidates.values()) {
            if (c.tier() >= minTier) {
                cells.watch(type, c.model());
                eligible.put(c.model(), cells.cell(type, c.model(), prior(c, type)));
                costs.put(c.model(), c.cost());
            }
        }
        if (eligible.isEmpty()) {
            return defaultModel;
        }
        String pick = AdaptiveBandit.pickBest(eligible, costs, qualityWeight, costWeight, rng);
        sessions.onPick(sid, pick, type);
        log.debug("Router [adaptive '{}']: {} -> {} (min tier {})", name, type, pick, minTier);
        return pick;
    }

    /** Signals of the turn that just arrived describe the previous answer: train the model that gave it. */
    private void credit(String sid, List<LlmMessage> msgs) {
        String user = null;
        String assistant = null;
        List<Map<String, Object>> calls = new ArrayList<>();
        List<Map<String, Object>> results = new ArrayList<>();
        int lastUser = -1;
        for (int i = msgs.size() - 1; i >= 0; i--) {
            if (msgs.get(i).getRole() == MessageRole.USER && msgs.get(i).getContent() != null) {
                lastUser = i;
                user = msgs.get(i).getContent();
                break;
            }
        }
        for (int i = lastUser - 1; i >= 0; i--) {
            LlmMessage m = msgs.get(i);
            if (m.getRole() == MessageRole.TOOL) {
                results.add(Map.of("content", m.getContent() == null ? "" : m.getContent()));
            } else if (m.getRole() == MessageRole.ASSISTANT) {
                assistant = m.getContent();
                if (m.getToolCalls() != null) {
                    m.getToolCalls().forEach(t -> calls.add(Map.of("name", String.valueOf(t.name()), "arguments", String.valueOf(t.arguments()))));
                }
                break;
            }
        }
        if (assistant == null && calls.isEmpty()) {
            return; // first turn: no previous answer to judge
        }
        sessions.onTurn(sid, new Turn(user, assistant, calls, results, null)).ifPresent(a -> {
            Candidate c = candidates.get(a.model());
            if (c != null) {
                cells.record(a.type(), a.model(), prior(c, a.type()), a.delta().deltaAlpha(), a.delta().deltaBeta());
            }
        });
    }

    private static String sessionKey(LlmChatRequest request, String firstUser) {
        String explicit = LlmRouter.sessionId(request);
        if (explicit != null) {
            return explicit;
        }
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(
                    ((request.getTenantId() == null ? "" : request.getTenantId()) + "\n" + firstUser).getBytes(StandardCharsets.UTF_8));
            return "h:" + java.util.HexFormat.of().formatHex(h);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int minTier(LlmChatRequest request) {
        Object v = request.getProviderOptions() == null ? null : request.getProviderOptions().get(MIN_QUALITY_TIER_OPTION);
        if (v == null) {
            return 1;
        }
        try {
            return Integer.parseInt(v.toString().trim());
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    /** The learned cell of {@code model} for {@code type} (prior plus learning), for tests and diagnostics. */
    public synchronized Cell cellOf(String model, RequestType type) {
        Candidate c = candidates.get(model);
        return cells.cell(type, model, prior(c, type));
    }

    /** Parses {@code code-generation} style names. */
    public static RequestType parseType(String s) {
        return RequestType.valueOf(s.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
    }
}
