package com.llmate.filter;

import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmChatResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Adds LLM context to the MDC (Mapped Diagnostic Context) and logs
 * every request and response in a structured format.
 *
 * <p>
 * MDC keys populated (available in all log appenders):
 * 
 * <pre>
 *   llm.provider  — resolved provider (e.g. "openai")
 *   llm.model     — resolved model    (e.g. "gpt-4o-mini")
 *   llm.tenant    — tenant ID if present
 *   llm.requestId — UUID for correlating request ↔ response logs
 * </pre>
 *
 * <p>
 * Works out-of-the-box with Logback, Log4j2, and structured JSON logging.
 */
@Component
public class AuditLoggingFilter implements LlmRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AuditLoggingFilter.class);

    @Override
    public int order() {
        return 5;
    }

    @Override
    public LlmChatRequest preProcess(LlmChatRequest request) {
        // Populate MDC for all downstream log statements
        MDC.put("llm.provider", safe(request.getProvider()));
        MDC.put("llm.model", safe(request.getModel()));
        if (request.getTenantId() != null)
            MDC.put("llm.tenant", request.getTenantId());

        log.info("LLMate ▶ Request  | provider={} model={} messages={} tenant={}",
                safe(request.getProvider()),
                safe(request.getModel()),
                request.getMessages().size(),
                safe(request.getTenantId()));

        return request;
    }

    @Override
    public LlmChatResponse postProcess(LlmChatRequest request,
            LlmChatResponse response,
            long durationMs) {
        log.info("LLMate ✓ Response | provider={} model={} tokens={} duration={}ms finishReason={}",
                response.getProvider(),
                response.getModel(),
                response.getUsage() != null ? response.getUsage().getTotalTokens() : "N/A",
                durationMs,
                response.finishReason() != null ? response.finishReason() : "N/A");

        clearMdc();
        return response;
    }

    @Override
    public void onError(LlmChatRequest request, Exception ex, long durationMs) {
        log.error("LLMate ✗ Error   | provider={} model={} duration={}ms error={} message={}",
                safe(request.getProvider()),
                safe(request.getModel()),
                durationMs,
                ex.getClass().getSimpleName(),
                ex.getMessage());

        clearMdc();
    }

    private void clearMdc() {
        MDC.remove("llm.provider");
        MDC.remove("llm.model");
        MDC.remove("llm.tenant");
    }

    private String safe(String s) {
        return s != null ? s : "unresolved";
    }
}
