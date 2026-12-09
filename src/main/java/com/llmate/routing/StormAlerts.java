package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmFailureKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Raises an alert when failures, fallbacks or cooldowns pile up ({@code llmate.routing.alerting.threshold-per-minute}):
 * a WARN in the log and, when set, a JSON POST to {@code webhook-url}. At most one alert per kind every {@code min-interval}.
 */
@Component
public class StormAlerts implements RoutingListener {

    private static final Logger log = LoggerFactory.getLogger(StormAlerts.class);

    private final int threshold;
    private final long minIntervalMs;
    private final LongSupplier clock;
    private final Consumer<String> sink;
    private final Map<String, ArrayDeque<Long>> events = new HashMap<>();
    private final Map<String, Long> lastAlert = new HashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public StormAlerts(LlmateProperties props) {
        this(props.getRouting().getAlerting(), System::currentTimeMillis, null);
    }

    public StormAlerts(LlmateProperties.AlertingConfig cfg, LongSupplier clock, Consumer<String> extraSink) {
        this.threshold = cfg.getThresholdPerMinute();
        this.minIntervalMs = cfg.getMinInterval().toMillis();
        this.clock = clock;
        String url = cfg.getWebhookUrl();
        Consumer<String> webhook = url == null || url.isBlank() ? m -> { } : m -> post(url, m);
        this.sink = extraSink != null ? extraSink : m -> {
            log.warn("LLMate alert: {}", m);
            webhook.accept(m);
        };
    }

    private static void post(String url, String message) {
        try {
            String body = "{\"text\":\"" + message.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
            java.net.http.HttpClient.newHttpClient().sendAsync(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                    .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding());
        } catch (RuntimeException e) {
            log.debug("LLMate alert webhook failed: {}", e.toString());
        }
    }

    private synchronized void record(String kind, String detail) {
        if (threshold <= 0) {
            return;
        }
        long now = clock.getAsLong();
        ArrayDeque<Long> q = events.computeIfAbsent(kind, k -> new ArrayDeque<>());
        q.addLast(now);
        while (!q.isEmpty() && now - q.peekFirst() > 60_000) {
            q.pollFirst();
        }
        Long last = lastAlert.get(kind);
        if (q.size() >= threshold && (last == null || now - last >= minIntervalMs)) {
            lastAlert.put(kind, now);
            sink.accept(q.size() + " " + kind + " in the last minute (last: " + detail + ")");
        }
    }

    @Override
    public void onFailure(String target, LlmFailureKind kind) {
        record("failures", target + " " + kind.configKey());
    }

    @Override
    public void onFallback(String from, String to, LlmFailureKind kind) {
        record("fallbacks", from + " -> " + to);
    }

    @Override
    public void onCooldown(String target, Duration duration, LlmFailureKind kind) {
        record("cooldowns", target);
    }
}
