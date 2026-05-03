# LLMate 🤖

**Universal AI Gateway for Java — The LiteLLM for the JVM**

One Spring Boot server. Multiple LLM providers. One unified REST API.
Route to OpenAI, Anthropic, and Ollama from a single endpoint — no code changes, no restarts.

---

## Why LLMate?

| Without LLMate                              | With LLMate                              |
|---------------------------------------------|------------------------------------------|
| Separate SDK per provider                   | One REST API for all providers           |
| Hard-coded model names in code              | Named aliases in application.properties  |
| No automatic fallback on outage             | Configurable fallback chain              |
| Roll your own retry / rate-limit logic      | Resilience4j built in                    |
| No unified metrics                          | Prometheus + Grafana ready               |
| Provider lock-in                            | Switch providers in one line of config   |

---

## Providers

| Provider  | Chat | Stream | Embed | Image | Audio | Moderation | Multimodal | Notes                     |
|-----------|------|--------|-------|-------|-------|------------|------------|---------------------------|
| OpenAI    | ✅   | ✅     | ✅    | ✅    | ✅    | ✅         | ✅         | gpt-4o, dall-e-3, whisper |
| Anthropic | ✅   | ✅     | ❌    | ❌    | ❌    | ❌         | ✅         | claude-3-5-sonnet         |
| Ollama    | ✅   | ✅     | ✅    | ❌    | ❌    | ❌         | ❌         | Local, free               |
| Google    | ✅   | ✅     | ❌    | ❌    | ❌    | ❌         | ✅         | gemini-2.0-flash          |
| Mistral   | ✅   | ✅     | ❌    | ❌    | ❌    | ✅         | ❌         | mistral-large-latest      |
| Groq      | ✅   | ✅     | ❌    | ❌    | ❌    | ❌         | ❌         | Ultra-fast inference      |
| DeepSeek  | ✅   | ✅     | ❌    | ❌    | ❌    | ❌         | ❌         | deepseek-chat, reasoner   |
| Perplexity| ✅   | ✅     | ❌    | ❌    | ❌    | ❌         | ❌         | sonar-pro, reasoning      |
| ... and 8 more! (NVIDIA, HuggingFace, MiniMax, Moonshot, ZhiPu, Cohere, QianFan, OCI GenAI) |

---

## Quick Start

### Prerequisites

| Tool       | Version | Where to get it                        |
|------------|---------|----------------------------------------|
| Java       | 21+     | https://adoptium.net                   |
| Maven      | 3.8+    | https://maven.apache.org               |
| OpenAI key | —       | https://platform.openai.com/api-keys   |
| Anthropic  | —       | https://console.anthropic.com          |

### 1. Configure API keys

Set environment variables (recommended — keeps secrets out of files):

```bash
export OPENAI_API_KEY=sk-...
export ANTHROPIC_API_KEY=sk-ant-...
```

Or edit `src/main/resources/application.properties` directly:

```properties
spring.ai.openai.api-key=sk-your-key-here
spring.ai.anthropic.api-key=sk-ant-your-key-here
```

### 2. Build

```bash
mvn clean package -DskipTests
```

> **Note on Vector Store (PGVector):** If you plan to use the built-in PGVector RAG capabilities, ensure you have a PostgreSQL database configured in `application.properties` (e.g., `spring.datasource.url=...`). By default, the application is configured to run without it via `@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)`.

### 3. Run

```bash
# Using Maven
mvn spring-boot:run

# Or run the fat JAR directly
java -jar target/llmate.jar
```

LLMate starts at **http://localhost:8080**

---

## API Reference

### POST /api/v1/chat — Blocking Chat

```bash
# Named alias (most common)
curl -X POST http://localhost:8080/api/v1/chat \
  -H "Content-Type: application/json" \
  -d '{
    "model": "fast",
    "messages": [
      {"role": "system",  "content": "You are a helpful Java tutor."},
      {"role": "user",    "content": "What is a record in Java 21?"}
    ]
  }'
```

```json
{
  "id": "3f8a2b1c",
  "provider": "openai",
  "model": "gpt-4o-mini",
  "content": "A record in Java 21 is a special kind of class...",
  "usage": { "promptTokens": 28, "completionTokens": 95, "totalTokens": 123 },
  "createdAt": "2026-02-23T10:15:30Z"
}
```

**Routing formats supported in the `model` field:**

| `model` value                              | Routes to                              |
|--------------------------------------------|----------------------------------------|
| `"fast"`                                   | alias → `openai/gpt-4o-mini`          |
| `"smart"`                                  | alias → `anthropic/claude-3-5-sonnet` |
| `"local"`                                  | alias → `ollama/llama3.2`             |
| `"openai/gpt-4o"`                          | LiteLLM shorthand (explicit)          |
| `"anthropic/claude-3-5-haiku-20241022"`    | LiteLLM shorthand (explicit)          |
| `null` / omitted                           | uses `llmate.routing.default-*`       |

---

### POST /api/v1/chat/stream — Streaming (SSE)

Each SSE event contains a raw text token delta.

```bash
curl -N -X POST http://localhost:8080/api/v1/chat/stream \
  -H "Content-Type: application/json" \
  -H "Accept: text/event-stream" \
  -d '{"model":"smart","messages":[{"role":"user","content":"Tell me a short story"}]}'
```

```
data: Once
data:  upon
data:  a
data:  time...
```

### POST /api/v1/chat/stream/json — Streaming with JSON chunks

Each SSE event is a JSON object — useful for JavaScript `EventSource` or clients needing metadata.

```bash
curl -N -X POST http://localhost:8080/api/v1/chat/stream/json \
  -H "Content-Type: application/json" \
  -H "Accept: text/event-stream" \
  -d '{"model":"fast","messages":[{"role":"user","content":"Hi!"}]}'
```

```
data: {"id":"abc123","provider":"openai","model":"gpt-4o-mini","delta":"Hi","done":false}
data: {"id":"abc123","provider":"openai","model":"gpt-4o-mini","delta":"!","done":false}
data: {"id":"abc123","provider":"openai","model":"gpt-4o-mini","delta":"","done":true}
```

---

### POST /api/v1/embed — Text Embeddings

```bash
curl -X POST http://localhost:8080/api/v1/embed \
  -H "Content-Type: application/json" \
  -d '{
    "provider": "openai",
    "model": "text-embedding-3-small",
    "inputs": [
      "Semantic search is powerful",
      "LLMate routes LLM calls across providers"
    ]
  }'
```

```json
{
  "provider": "openai",
  "model": "text-embedding-3-small",
  "count": 2,
  "dimensions": 1536,
  "embeddings": [[0.012, -0.034, ...], [0.087, 0.001, ...]]
}
```

**Ollama embeddings (free, local):**

```bash
curl -X POST http://localhost:8080/api/v1/embed \
  -d '{"provider":"ollama","model":"nomic-embed-text","inputs":["Hello world"]}'
```

---

### Additional Multimodal & Tool Capabilities
- **POST /api/v1/images/generate** — Generate images using OpenAI (DALL-E 3)
- **POST /api/v1/audio/transcribe** — Transcribe audio using OpenAI (Whisper)
- **POST /api/v1/audio/tts** — Text-to-Speech using OpenAI
- **POST /api/v1/moderation** — Content moderation (OpenAI)
- **Chat Memory & Tools** — Built-in `LlmChatMemoryService` and `LlmToolCallingService`

---

### GET /api/v1/providers

```bash
curl http://localhost:8080/api/v1/providers
```

```json
[
  {
    "providerId": "anthropic",
    "displayName": "Anthropic",
    "capabilities": ["CHAT", "STREAMING", "TOOL_CALLING", "VISION"],
    "available": true
  },
  {
    "providerId": "ollama",
    "displayName": "Ollama (local)",
    "capabilities": ["CHAT", "EMBEDDINGS", "STREAMING"],
    "available": false
  },
  {
    "providerId": "openai",
    "displayName": "OpenAI",
    "capabilities": ["CHAT", "EMBEDDINGS", "JSON_MODE", "STREAMING", "TOOL_CALLING", "VISION"],
    "available": true
  }
]
```

### GET /api/v1/models

```bash
curl http://localhost:8080/api/v1/models
```

```json
{
  "defaultProvider": "openai",
  "defaultModel": "gpt-4o-mini",
  "aliases": {
    "fast": "openai/gpt-4o-mini",
    "smart": "anthropic/claude-3-5-sonnet-20241022",
    "local": "ollama/llama3.2"
  },
  "fallbacks": ["openai/gpt-4o-mini", "anthropic/claude-3-5-haiku-20241022", "ollama/llama3.2"]
}
```

### GET /api/v1/health

```bash
curl http://localhost:8080/api/v1/health
```

```json
{
  "status": "UP",
  "application": "LLMate",
  "availableProviders": 2,
  "totalProviders": 3,
  "providers": [
    {"id": "openai",    "name": "OpenAI",        "available": true},
    {"id": "anthropic", "name": "Anthropic",     "available": true},
    {"id": "ollama",    "name": "Ollama (local)", "available": false}
  ]
}
```

---

## Configuration

All configuration lives in `src/main/resources/application.properties`.

### Adding your own aliases (zero code required)

```properties
# Add any alias pointing to any provider/model
llmate.routing.aliases.mybot=openai/gpt-4o
llmate.routing.aliases.summary=anthropic/claude-3-5-haiku-20241022
llmate.routing.aliases.fast-local=ollama/phi3

# Then use it:
# curl -d '{"model":"mybot","messages":[...]}' /api/v1/chat
```

### Disable a provider (no key / not using it)

```properties
llmate.providers.openai.enabled=false
```

### Change default routing

```properties
llmate.routing.default-provider=anthropic
llmate.routing.default-model=claude-3-5-sonnet-20241022
```

---

## Using Ollama (Free Local Models)

```bash
# 1. Install Ollama
brew install ollama           # macOS
# or download from https://ollama.ai

# 2. Start the server
ollama serve

# 3. Pull models (pick what you need)
ollama pull llama3.2          # 3B — fast, great for most tasks
ollama pull mistral           # 7B — strong reasoning
ollama pull phi3              # Microsoft 3.8B — small but smart
ollama pull gemma2            # Google 9B — excellent quality
ollama pull codellama         # Code-focused Llama
ollama pull nomic-embed-text  # Embeddings (required for /api/v1/embed)

# 4. Enable in application.properties (already enabled by default)
# llmate.providers.ollama.enabled=true

# 5. Call it
curl -X POST http://localhost:8080/api/v1/chat \
  -H "Content-Type: application/json" \
  -d '{"model":"local","messages":[{"role":"user","content":"Hello from Ollama!"}]}'
```

Or use Docker:

```bash
docker compose up -d          # starts Ollama in a container
# Pulls llama3.2 + nomic-embed-text automatically on first start
```

---

## Adding a Custom Provider

Implement one interface and annotate with `@Component`:

```java
package com.mycompany.llmate;

import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.util.Set;

@Component
@ConditionalOnProperty(name = "llmate.providers.myai.enabled", havingValue = "true")
public class MyAiAdapter implements LlmProviderAdapter {

    @Override
    public String providerId()  { return "myai"; }

    @Override
    public String displayName() { return "My Custom AI"; }

    @Override
    public Set<LlmCapability> capabilities() {
        return Set.of(LlmCapability.CHAT);
    }

    @Override
    public LlmChatResponse chat(LlmChatRequest request) {
        // Call your API here...
        String content = callMyApi(request.messages());
        return new LlmChatResponse(
            UUID.randomUUID().toString(), "myai", request.model(),
            List.of(new LlmChoice(0, LlmMessage.assistant(content), "stop")),
            LlmUsage.empty(), Instant.now()
        );
    }
}
```

Enable it and add an alias — done:

```properties
llmate.providers.myai.enabled=true
llmate.routing.aliases.mymodel=myai/my-model-v1
```

```bash
curl -d '{"model":"mymodel","messages":[...]}' /api/v1/chat
```

---

## Observability

### Prometheus + Grafana

All metrics are available at `GET /actuator/prometheus`.

```bash
# Request rate by provider
curl http://localhost:8080/actuator/prometheus | grep llmate_chat_requests

# Latency
curl http://localhost:8080/actuator/prometheus | grep llmate_chat_latency

# Token usage
curl http://localhost:8080/actuator/prometheus | grep llmate_tokens
```

**Grafana queries:**

```promql
# Requests per second by provider
rate(llmate_chat_requests_total[5m])

# P99 latency
histogram_quantile(0.99, rate(llmate_chat_latency_seconds_bucket[5m]))

# Total tokens today
increase(llmate_tokens_prompt_total[24h])
+ increase(llmate_tokens_completion_total[24h])

# Error rate
rate(llmate_errors_total[5m])
```

### Structured Logging

Every request/response is logged with MDC context:

```
10:15:30.421 INFO  com.llmate.filter.AuditLoggingFilter — LLMate ▶ Request  | provider=unresolved model=fast messages=2 tenant=null
10:15:31.883 INFO  com.llmate.filter.AuditLoggingFilter — LLMate ✓ Response | provider=openai model=gpt-4o-mini tokens=123 duration=1462ms finishReason=stop
```

---

## Project Structure

```
llmate.com/
├── pom.xml                                        Single Maven module
├── docker-compose.yml                             Ollama setup
│
└── src/main/java/com/llmate/
    │
    ├── LLMateApplication.java                     @SpringBootApplication entry point
    │
    ├── model/                                     Unified request/response model
    │   ├── LlmChatRequest.java                    Request with fluent builder
    │   ├── LlmChatResponse.java                   Response with helpers
    │   ├── LlmStreamChunk.java                    SSE streaming token
    │   ├── LlmEmbeddingRequest.java
    │   ├── LlmEmbeddingResponse.java
    │   ├── LlmMessage.java
    │   ├── LlmChoice.java
    │   ├── LlmUsage.java
    │   ├── MessageRole.java
    │   └── LlmCapability.java
    │
    ├── provider/                                  Provider adapter layer
    │   ├── LlmProviderAdapter.java                SPI interface — implement to add providers
    │   ├── ProviderRegistry.java                  Auto-discovers all @Component adapters
    │   ├── openai/OpenAiProviderAdapter.java      OpenAI: chat + stream + embeddings
    │   ├── anthropic/AnthropicProviderAdapter.java Anthropic: chat + stream
    │   └── ollama/OllamaProviderAdapter.java      Ollama: chat + stream + embeddings (local)
    │
    ├── routing/
    │   ├── LlmRouter.java                         Resolves alias/shorthand/explicit/default
    │   └── ProviderResolution.java                Result of routing
    │
    ├── filter/                                    Pre/post interceptor pipeline
    │   ├── LlmRequestFilter.java                  Interface — @Component to register
    │   ├── AuditLoggingFilter.java                MDC + structured logging  (order=5)
    │   ├── MetricsFilter.java                     Micrometer metrics        (order=10)
    │   └── RetryFilter.java                       Resilience4j retry        (order=50)
    │
    ├── gateway/
    │   └── LlmGateway.java                        Primary bean — inject this in your code
    │
    ├── config/
    │   ├── LlmateProperties.java                  All llmate.* configuration properties
    │   └── LlmateHealthIndicator.java             /actuator/health integration
    │
    ├── controller/
    │   └── LlmController.java                     REST API (/api/v1/*)
    │
    └── dto/                                       JSON request/response shapes
        ├── ChatRequestDto.java
        ├── ChatResponseDto.java
        ├── ChatMessageDto.java
        ├── EmbeddingRequestDto.java
        ├── EmbeddingResponseDto.java
        ├── ProviderInfoDto.java
        └── ErrorDto.java
```

---

## Running Tests

```bash
# All tests (no API keys needed — providers disabled in test profile)
mvn test

# Specific test
mvn test -Dtest=LLMateApplicationTests
```

---

## Build a Deployable JAR

```bash
mvn clean package -DskipTests
java -jar target/llmate.jar
```

The fat JAR is self-contained and includes an embedded Tomcat server.

---

## License

Apache 2.0 — free to use, modify, and redistribute.

---

*LLMate — https://llmate.com*
