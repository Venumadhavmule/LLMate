package com.llmate.filter;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmChatResponse;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * Records Micrometer metrics for every LLM call.
 * All metrics are tagged with provider, model, and tenant.
 *
 * <h3>Metrics produced (all queryable at /actuator/prometheus):</h3>
 * 
 * <pre>
 *   llmate_chat_requests_total        [provider, model, tenant, outcome]
 *   llmate_chat_latency_seconds       [provider, model]         histogram
 *   llmate_tokens_prompt_total        [provider, model]         counter
 *   llmate_tokens_completion_total    [provider, model]         counter
 *   llmate_errors_total               [provider, model, error]  counter
 * </pre>
 *
 * <h3>Grafana query examples:</h3>
 * 
 * <pre>
 *   # Request rate by provider
 *   rate(llmate_chat_requests_total[5m])
 *
 *   # P99 latency
 *   histogram_quantile(0.99, rate(llmate_chat_latency_seconds_bucket[5m]))
 *
 *   # Total tokens consumed today
 *   increase(llmate_tokens_prompt_total[24h]) + increase(llmate_tokens_completion_total[24h])
 * </pre>
 */
@Component
public class MetricsFilter implements LlmRequestFilter {

    private final MeterRegistry meter;

    public MetricsFilter(MeterRegistry meter) {
        this.meter = meter;
    }

    @Override
    public int order() {
        return 10;
    }

    @Override
    public LlmChatRequest preProcess(LlmChatRequest request) {
        meter.counter("llmate.chat.requests.total",
                "provider", safe(request.getProvider()),
                "model", safe(request.getModel()),
                "tenant", safe(request.getTenantId()),
                "outcome", "initiated").increment();
        return request;
    }

    @Override
    public LlmChatResponse postProcess(LlmChatRequest request,
            LlmChatResponse response,
            long durationMs) {
        Tags tags = Tags.of(
                "provider", response.getProvider(),
                "model", response.getModel(),
                "tenant", safe(request.getTenantId()));

        // Latency histogram
        Timer.builder("llmate.chat.latency")
                .description("LLM chat completion latency")
                .tags(tags)
                .register(meter)
                .record(durationMs, TimeUnit.MILLISECONDS);

        // Token counters
        if (response.getUsage() != null) {
            meter.counter("llmate.tokens.prompt", tags).increment(response.getUsage().getPromptTokens());
            meter.counter("llmate.tokens.completion", tags).increment(response.getUsage().getCompletionTokens());
        }

        // Success counter
        meter.counter("llmate.chat.requests.total",
                "provider", response.getProvider(),
                "model", response.getModel(),
                "tenant", safe(request.getTenantId()),
                "outcome", "success").increment();

        return response;
    }

    @Override
    public void onError(LlmChatRequest request, Exception ex, long durationMs) {
        meter.counter("llmate.errors.total",
                "provider", safe(request.getProvider()),
                "model", safe(request.getModel()),
                "tenant", safe(request.getTenantId()),
                "error", ex.getClass().getSimpleName()).increment();

        // Also record latency for errors (useful for timeout detection)
        Timer.builder("llmate.chat.latency")
                .description("LLM chat completion latency")
                .tags("provider", safe(request.getProvider()), "model", safe(request.getModel()),
                        "tenant", safe(request.getTenantId()))
                .register(meter)
                .record(durationMs, TimeUnit.MILLISECONDS);
    }

    private String safe(String s) {
        return s != null ? s : "unknown";
    }
}
