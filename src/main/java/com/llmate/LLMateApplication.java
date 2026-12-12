package com.llmate;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * ██╗ ██╗ ███╗ ███╗ █████╗ ████████╗███████╗
 * ██║ ██║ ████╗ ████║██╔══██╗╚══██╔══╝██╔════╝
 * ██║ ██║ ██╔████╔██║███████║ ██║ █████╗
 * ██║ ██║ ██║╚██╔╝██║██╔══██║ ██║ ██╔══╝
 * ███████╗███████╗██║ ╚═╝ ██║██║ ██║ ██║ ███████╗
 * ╚══════╝╚══════╝╚═╝ ╚═╝╚═╝ ╚═╝ ╚═╝ ╚══════╝
 *
 * Universal AI Gateway for Java — LiteLLM for the JVM
 * https://llmate.com
 *
 * One server. Multiple LLM providers. Unified REST API.
 *
 * ─────────────────────────────────────────────────────
 * Supported Providers (configure in application.properties):
 *
 * ● OpenAI gpt-4o, gpt-4o-mini, text-embedding-3-small, ...
 * ● Anthropic claude-3-5-sonnet, claude-3-opus, claude-3-haiku, ...
 * ● Ollama llama3.2, mistral, phi3, gemma2, ... (local, FREE)
 *
 * ─────────────────────────────────────────────────────
 * API Endpoints:
 *
 * POST /api/v1/chat → Blocking chat completion
 * POST /api/v1/chat/stream → Streaming chat (SSE / token-by-token)
 * POST /api/v1/embed → Text embeddings
 * GET /api/v1/providers → List active providers + capabilities
 * GET /api/v1/models → List model aliases & routing table
 * GET /api/v1/health → Gateway health summary
 * GET /actuator/health → Spring Boot health (incl. provider status)
 * GET /actuator/prometheus → Prometheus metrics for Grafana
 *
 * ─────────────────────────────────────────────────────
 * Quick Start:
 *
 * export OPENAI_API_KEY=sk-...
 * export ANTHROPIC_API_KEY=sk-ant-...
 * mvn spring-boot:run
 *
 * curl -X POST http://localhost:8080/api/v1/chat \
 * -H "Content-Type: application/json" \
 * -d '{"model":"fast","messages":[{"role":"user","content":"Hello LLMate!"}]}'
 * ─────────────────────────────────────────────────────
 */
@SpringBootApplication(exclude = {
        // org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration.class,
        org.springframework.ai.vectorstore.pgvector.autoconfigure.PgVectorStoreAutoConfiguration.class
})
public class LLMateApplication {

    public static void main(String[] args) {
        System.out.println("""
                +======================================================+
                |         LLMate - Universal AI Gateway                 |
                |         The LiteLLM for Java                          |
                |         Starting on http://localhost:8080             |
                +======================================================+
                """);
        SpringApplication app = new SpringApplication(LLMateApplication.class);
        // The router owns retries: Spring AI's own RetryTemplate (10 attempts, up to 3 min of
        // backoff) must not run underneath it. Lowest precedence, so users can still override.
        // Audio uploads (/audio/transcriptions): OpenAI's 25 MB limit instead of Spring's 1 MB default.
        app.setDefaultProperties(java.util.Map.of("spring.ai.retry.max-attempts", "1",
                "spring.servlet.multipart.max-file-size", "25MB",
                "spring.servlet.multipart.max-request-size", "26MB"));
        app.run(args);
    }
}
