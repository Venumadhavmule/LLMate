package com.llmate.routing;

import com.llmate.routing.AdaptiveBandit.Cell;
import com.llmate.routing.AdaptiveBandit.RequestType;
import com.llmate.store.SharedStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * The learned part of the adaptive router's cells (LiteLLM {@code update_queue.py}): only the <em>deltas</em> of alpha and
 * beta are stored, the cold-start prior is recomputed from the model's declared tier, so changing a tier in the config
 * moves every cell that has little data. Updates are applied locally at once, batched, and flushed to the
 * {@link SharedStore} (one {@code increment} per cell and component) at most every {@code flushEvery} (LiteLLM ~10 s);
 * the same flush reads the fleet's totals back, so instances learn from each other. Without a store the deltas stay in
 * process. A store failure keeps the batch for the next flush. Flushing is driven by the calls (no thread). Thread-safe.
 * Keys: {@code adaptive_router:{router}:{requestType}:{model}:{alpha|beta}}.
 */
public final class AdaptiveCells {

    private static final Logger log = LoggerFactory.getLogger(AdaptiveCells.class);

    private record Delta(double alpha, double beta) {
        Delta plus(double a, double b) {
            return new Delta(alpha + a, beta + b);
        }
    }

    private final String router;
    private final SharedStore store;
    private final LongSupplier nowMs;
    private final long flushEveryMs;
    /** Totals known fleet-wide at the last flush, without the unflushed local batch. */
    private final Map<String, Delta> remote = new HashMap<>();
    private final Map<String, Delta> pending = new HashMap<>();
    private long lastFlush;

    public AdaptiveCells(String router, SharedStore store, Duration flushEvery, LongSupplier nowMs) {
        this.router = router;
        this.store = store;
        this.flushEveryMs = flushEvery.toMillis();
        this.nowMs = nowMs;
        this.lastFlush = nowMs.getAsLong();
    }

    private String key(RequestType type, String model) {
        return "adaptive_router:" + router + ":" + type.name().toLowerCase(java.util.Locale.ROOT) + ":" + model;
    }

    /** The posterior: {@code prior} plus what was learned (fleet-wide at the last flush, plus this instance's unflushed batch). */
    public synchronized Cell cell(RequestType type, String model, Cell prior) {
        maybeFlush();
        Delta d = total(key(type, model));
        return new Cell(prior.alpha() + d.alpha(), prior.beta() + d.beta());
    }

    /**
     * Records a learning update on top of {@code prior}. Like {@link AdaptiveBandit#applyDelta} it is dropped when the
     * cell would exceed the sample cap; returns whether it was kept.
     */
    public synchronized boolean record(RequestType type, String model, Cell prior, double deltaAlpha, double deltaBeta) {
        if (deltaAlpha == 0 && deltaBeta == 0) {
            return false;
        }
        String k = key(type, model);
        Delta d = total(k);
        Cell now = new Cell(prior.alpha() + d.alpha(), prior.beta() + d.beta());
        if (AdaptiveBandit.applyDelta(now, deltaAlpha, deltaBeta) == now) {
            return false;
        }
        seen.add(k);
        pending.merge(k, new Delta(deltaAlpha, deltaBeta), (x, y) -> x.plus(y.alpha(), y.beta()));
        maybeFlush();
        return true;
    }

    private Delta total(String k) {
        Delta r = remote.getOrDefault(k, new Delta(0, 0));
        Delta p = pending.get(k);
        return p == null ? r : r.plus(p.alpha(), p.beta());
    }

    private void maybeFlush() {
        if (nowMs.getAsLong() - lastFlush >= flushEveryMs) {
            flush();
        }
    }

    /** Writes the batch and re-reads the fleet's totals; without a store the batch is folded into the local totals. */
    public synchronized void flush() {
        lastFlush = nowMs.getAsLong();
        if (store == null) {
            pending.forEach((k, d) -> remote.merge(k, d, (x, y) -> x.plus(y.alpha(), y.beta())));
            pending.clear();
            return;
        }
        try {
            for (Map.Entry<String, Delta> e : new ArrayList<>(pending.entrySet())) {
                if (e.getValue().alpha() != 0) {
                    store.increment(e.getKey() + ":alpha", e.getValue().alpha(), null);
                }
                if (e.getValue().beta() != 0) {
                    store.increment(e.getKey() + ":beta", e.getValue().beta(), null);
                }
                pending.remove(e.getKey());
            }
            List<String> keys = new ArrayList<>();
            for (String k : knownKeys()) {
                keys.add(k + ":alpha");
                keys.add(k + ":beta");
            }
            Map<String, String> values = keys.isEmpty() ? Map.of() : store.getMany(keys);
            for (String k : knownKeys()) {
                remote.put(k, new Delta(parse(values.get(k + ":alpha")), parse(values.get(k + ":beta"))));
            }
        } catch (RuntimeException e) {
            log.warn("LLMate: adaptive router flush failed, the batch is kept: {}", e.toString());
        }
    }

    /** Cells this instance has seen (read or written). */
    private final java.util.Set<String> seen = new java.util.HashSet<>();

    private java.util.Set<String> knownKeys() {
        return seen;
    }

    /**
     * Registers a cell to be refreshed from the store at the next flush (cells are otherwise only read back once they
     * were written by this instance).
     */
    public synchronized void watch(RequestType type, String model) {
        seen.add(key(type, model));
    }

    private static double parse(String s) {
        try {
            return s == null ? 0 : Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
