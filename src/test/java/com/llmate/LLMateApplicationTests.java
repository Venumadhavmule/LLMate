package com.llmate;

import com.llmate.gateway.LlmGateway;
import com.llmate.provider.ProviderRegistry;
import com.llmate.routing.LlmRouter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests for LLMate.
 *
 * All providers are disabled in the test profile so no real API calls are made.
 * The tests verify that:
 * - The Spring context loads correctly
 * - Core beans are wired up
 * - REST endpoints respond with expected HTTP status codes
 */
@org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        // Disable all providers — no real API calls in tests
        "llmate.providers.openai.enabled=false",
        "llmate.providers.anthropic.enabled=false",
        "llmate.providers.ollama.enabled=false",
        "llmate.providers.mistral.enabled=false",

        // Stub keys so Spring AI auto-config doesn't fail at startup
        "spring.ai.openai.api-key=test-key-openai",
        "spring.ai.anthropic.api-key=test-key-anthropic",
        "spring.ai.ollama.base-url=http://localhost:19999",
        "spring.ai.mistralai.api-key=test-key-mistral",

        // No database in tests (JDBC is on the classpath via the pgvector starter)
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",

        // Silence startup logs in tests
        "logging.level.com.llmate=WARN",
        "logging.level.org.springframework.ai=WARN"
})
class LLMateApplicationTests {

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    LlmGateway gateway;

    @Autowired
    ProviderRegistry registry;

    @Autowired
    LlmRouter router;

    // ── Context loads ──────────────────────────────────────

    @Test
    @DisplayName("Spring context loads and all core beans are wired")
    void contextLoads() {
        assertThat(gateway).isNotNull();
        assertThat(registry).isNotNull();
        assertThat(router).isNotNull();
    }

    @Test
    @DisplayName("ProviderRegistry is empty when all providers are disabled")
    void noProvidersRegisteredWhenAllDisabled() {
        assertThat(registry.size()).isZero();
        assertThat(registry.all()).isEmpty();
    }

    // ── REST API ───────────────────────────────────────────

    @Test
    @DisplayName("GET /api/v1/providers returns 200 with empty list")
    void getProvidersReturnsEmptyList() {
        ResponseEntity<Object[]> response = rest.getForEntity(
                "http://localhost:" + port + "/api/v1/providers", Object[].class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEmpty();
    }

    @Test
    @DisplayName("GET /api/v1/health returns 503 when no providers available")
    void healthReturnsDownWhenNoProviders() {
        ResponseEntity<Map> response = rest.getForEntity(
                "http://localhost:" + port + "/api/v1/health", Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).containsKey("status");
        assertThat(response.getBody().get("status")).isEqualTo("DOWN");
    }

    @Test
    @DisplayName("GET /api/v1/models returns routing table")
    void getModelsReturnsRoutingTable() {
        ResponseEntity<Map> response = rest.getForEntity(
                "http://localhost:" + port + "/api/v1/models", Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsKeys("defaultProvider", "defaultModel", "aliases", "fallbacks");
    }

    @Test
    @DisplayName("POST /api/v1/chat returns 404 when no provider found")
    void chatReturnsErrorWhenNoProviderFound() {
        var body = Map.of(
                "model", "fast",
                "messages", new Object[] { Map.of("role", "user", "content", "Hello!") });
        ResponseEntity<Map> response = rest.postForEntity(
                "http://localhost:" + port + "/api/v1/chat", body, Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).containsKey("error");
    }

    @Test
    @DisplayName("GET /actuator/health returns Spring Boot health")
    void actuatorHealthIsReachable() {
        ResponseEntity<Map> response = rest.getForEntity(
                "http://localhost:" + port + "/actuator/health", Map.class);
        // Health may return 503 (DOWN) when no providers are registered, which is
        // correct.
        assertThat(response.getStatusCode().value()).isIn(200, 503);
        assertThat(response.getBody()).containsKey("status");
    }
}
