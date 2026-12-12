package com.llmate.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Periodically pulls a LiteLLM-format price file from a URL (LiteLLM {@code model-catalog-refresh}) and overlays it on
 * the catalogue. A failed fetch or an unreadable body keeps the entries already loaded.
 */
public final class ModelCatalogRefresher implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ModelCatalogRefresher.class);

    private final ModelCatalog catalog;
    private final Supplier<String> source;
    private final Duration interval;
    private ScheduledExecutorService scheduler;

    public ModelCatalogRefresher(ModelCatalog catalog, String url, Duration interval) {
        this(catalog, () -> fetch(url), interval);
    }

    ModelCatalogRefresher(ModelCatalog catalog, Supplier<String> source, Duration interval) {
        this.catalog = catalog;
        this.source = source;
        this.interval = interval;
    }

    private static String fetch(String url) {
        try {
            HttpResponse<String> r = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build().send(
                    HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) {
                throw new IllegalStateException("HTTP " + r.statusCode());
            }
            return r.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** One refresh; returns the number of entries read, or -1 when it failed (the catalogue is then unchanged). */
    public int refreshOnce() {
        try {
            var parsed = ModelCatalog.parse(new ObjectMapper().readTree(source.get()));
            if (parsed.isEmpty()) {
                log.warn("LLMate model catalog refresh: no model in the downloaded file, keeping the current one");
                return -1;
            }
            catalog.overlay(parsed);
            log.info("LLMate model catalog refreshed: {} entries", parsed.size());
            return parsed.size();
        } catch (Exception e) {
            log.warn("LLMate model catalog refresh failed, keeping the current one: {}", e.toString());
            return -1;
        }
    }

    public void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "llmate-catalog-refresh");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::refreshOnce, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
