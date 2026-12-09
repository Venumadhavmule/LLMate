package com.llmate.routing;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Semantic router (LiteLLM {@code auto_router}, which wraps the semantic-router library): a request is embedded and
 * compared with the example utterances of each route; the best route above its threshold names the model to call, else
 * the default model serves. The utterance index is built lazily on first use (a failure is not cached, the next call
 * retries) and kept in memory.
 *
 * <p>Matching follows semantic-router: cosine similarity to every utterance, the {@value #TOP_K} nearest kept, their
 * scores summed per route, the route with the highest sum chosen, and it must also have a single utterance scoring
 * above its threshold.
 */
public final class AutoRouter {

    static final int TOP_K = 5;
    /** The semantic-router default threshold, used when a route sets none. */
    public static final double DEFAULT_THRESHOLD = 0.3;

    /** Embeds texts with the named embedding model (a group, alias or provider/model); may throw. */
    @FunctionalInterface
    public interface Embedder {
        List<float[]> embed(String model, List<String> texts);
    }

    /** One route: the model to call, its example utterances and its score threshold (null = 0.3). */
    public record Route(String target, List<String> utterances, Double threshold) { }

    /** The outcome of one routing: the model to call, the route that matched (null = default) and its best score. */
    public record Decision(String model, String route, double score, boolean failed) { }

    private final String name;
    private final String embeddingModel;
    private final String defaultModel;
    private final int maxInputChars;
    private final List<Route> routes;
    private final Embedder embedder;

    private volatile List<Entry> index;

    private record Entry(String route, float[] vector) { }

    public AutoRouter(String name, String embeddingModel, String defaultModel, int maxInputChars, List<Route> routes,
            Embedder embedder) {
        this.name = name;
        this.embeddingModel = embeddingModel;
        this.defaultModel = defaultModel;
        this.maxInputChars = maxInputChars;
        this.routes = List.copyOf(routes);
        this.embedder = embedder;
    }

    public String name() {
        return name;
    }

    private String clamp(String text) {
        return maxInputChars > 0 && text.length() > maxInputChars ? text.substring(0, maxInputChars) : text;
    }

    private List<Entry> index() {
        List<Entry> idx = index;
        if (idx != null) {
            return idx;
        }
        synchronized (this) {
            if (index == null) {
                List<String> docs = new ArrayList<>();
                List<String> owners = new ArrayList<>();
                for (Route r : routes) {
                    for (String u : r.utterances()) {
                        if (u != null && !u.isBlank()) {
                            docs.add(clamp(u));
                            owners.add(r.target());
                        }
                    }
                }
                List<Entry> built = new ArrayList<>();
                if (!docs.isEmpty()) {
                    List<float[]> vectors = embedder.embed(embeddingModel, docs);
                    if (vectors == null || vectors.size() != docs.size()) {
                        throw new IllegalStateException("embedding model returned " + (vectors == null ? 0 : vectors.size())
                                + " vectors for " + docs.size() + " utterances");
                    }
                    for (int i = 0; i < docs.size(); i++) {
                        built.add(new Entry(owners.get(i), vectors.get(i)));
                    }
                }
                index = List.copyOf(built);
            }
            return index;
        }
    }

    /**
     * Routes {@code text}: the best route's model, else the default model. An embedding failure never fails the request
     * (LiteLLM: choosing a model is a routing decision): the default model serves and the decision is marked failed.
     */
    public Decision route(String text) {
        try {
            List<Entry> idx = index();
            if (idx.isEmpty()) {
                return new Decision(defaultModel, null, 0, false);
            }
            List<float[]> q = embedder.embed(embeddingModel, List.of(clamp(text == null ? "" : text)));
            if (q == null || q.isEmpty()) {
                throw new IllegalStateException("embedding model returned no vector");
            }
            record Scored(String route, double score) { }
            List<Scored> top = idx.stream().map(e -> new Scored(e.route(), cosine(q.get(0), e.vector())))
                    .sorted(Comparator.comparingDouble(Scored::score).reversed()).limit(TOP_K).toList();
            Map<String, Double> sums = new LinkedHashMap<>();
            Map<String, Double> best = new LinkedHashMap<>();
            for (Scored s : top) {
                sums.merge(s.route(), s.score(), Double::sum);
                best.merge(s.route(), s.score(), Math::max);
            }
            Optional<Map.Entry<String, Double>> winner = sums.entrySet().stream().max(Map.Entry.comparingByValue());
            if (winner.isEmpty()) {
                return new Decision(defaultModel, null, 0, false);
            }
            String route = winner.get().getKey();
            double score = best.get(route);
            Route r = routes.stream().filter(x -> x.target().equals(route)).findFirst().orElseThrow();
            double threshold = r.threshold() != null ? r.threshold() : DEFAULT_THRESHOLD;
            return score > threshold ? new Decision(route, route, score, false) : new Decision(defaultModel, null, score, false);
        } catch (RuntimeException e) {
            return new Decision(defaultModel, null, 0, true);
        }
    }

    static double cosine(float[] a, float[] b) {
        double dot = 0;
        double na = 0;
        double nb = 0;
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            dot += (double) a[i] * b[i];
            na += (double) a[i] * a[i];
            nb += (double) b[i] * b[i];
        }
        return na == 0 || nb == 0 ? 0 : dot / (Math.sqrt(na) * Math.sqrt(nb));
    }
}
