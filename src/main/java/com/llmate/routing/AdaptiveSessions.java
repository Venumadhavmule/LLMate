package com.llmate.routing;

import com.llmate.routing.AdaptiveBandit.RequestType;
import com.llmate.routing.AdaptiveSignals.Delta;
import com.llmate.routing.AdaptiveSignals.Session;
import com.llmate.routing.AdaptiveSignals.Turn;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * Per-conversation state of the adaptive router (LiteLLM keeps 1 024 sessions for 24 h). A turn's signals describe how the
 * <em>previous</em> answer went, so they are credited to the model that served the previous turn
 * ({@link Attribution#model()}), in the cell of the request type classified on the session's first turn. Thread-safe.
 */
public final class AdaptiveSessions {

    /** The bandit update caused by one incoming turn. */
    public record Attribution(String model, RequestType type, Delta delta) {
    }

    private static final class Entry {
        final Session session;
        long touched;

        Entry(Session session, long touched) {
            this.session = session;
            this.touched = touched;
        }
    }

    private final int maxSessions;
    private final long ttlMs;
    private final LongSupplier nowMs;
    private final Map<String, Entry> sessions = new LinkedHashMap<>(16, 0.75f, true);

    public AdaptiveSessions(int maxSessions, Duration ttl, LongSupplier nowMs) {
        this.maxSessions = Math.max(1, maxSessions);
        this.ttlMs = ttl.toMillis();
        this.nowMs = nowMs;
    }

    /**
     * An incoming turn of {@code sessionId}: the signals are detected and credited to the session's current model.
     * Empty for a new or expired session (nothing to credit yet) and when no signal fired.
     */
    public synchronized Optional<Attribution> onTurn(String sessionId, Turn turn) {
        Entry e = live(sessionId);
        if (e == null) {
            return Optional.empty();
        }
        Delta d = e.session.apply(turn);
        return d.anyFired() ? Optional.of(new Attribution(e.session.model(), e.session.type(), d)) : Optional.empty();
    }

    /** The pick for a request: a new session is opened with the first-turn {@code type}; a known one keeps its type and changes model. */
    public synchronized void onPick(String sessionId, String model, RequestType type) {
        Entry e = live(sessionId);
        long now = nowMs.getAsLong();
        if (e == null || !e.session.model().equals(model)) {
            RequestType t = e == null ? type : e.session.type();
            Session fresh = new Session(model, t);
            if (e != null) {
                fresh.inherit(e.session);
            }
            sessions.put(sessionId, new Entry(fresh, now));
        } else {
            e.touched = now;
        }
        while (sessions.size() > maxSessions) {
            var it = sessions.keySet().iterator();
            it.next();
            it.remove();
        }
    }

    /** The model that served the session's last pick, if the session is still known. */
    public synchronized Optional<String> modelOf(String sessionId) {
        Entry e = live(sessionId);
        return e == null ? Optional.empty() : Optional.of(e.session.model());
    }

    public synchronized int size() {
        return sessions.size();
    }

    private Entry live(String sessionId) {
        Entry e = sessions.get(sessionId);
        if (e == null) {
            return null;
        }
        long now = nowMs.getAsLong();
        if (now - e.touched > ttlMs) {
            sessions.remove(sessionId);
            return null;
        }
        e.touched = now;
        return e;
    }
}
