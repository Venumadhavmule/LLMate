# LLMate Working Procedure & Architecture

This document provides a comprehensive operational breakdown and architectural overview of LLMate. It is intended for developers, maintainers, and users looking to deeply understand how requests flow through the system and how multiple providers are orchestrated seamlessly.

## Core Architecture Structure

LLMate is designed around the **Adapter Pattern** combined with a **Strategy Registry**. 

```mermaid
flowchart TD
    %% Styling Definitions
    classDef client fill:#b4befe,stroke:#313244,stroke-width:2px,color:#11111b,font-weight:bold,rx:5,ry:5
    classDef core fill:#cba6f7,stroke:#313244,stroke-width:2px,color:#11111b,font-weight:bold,rx:5,ry:5
    classDef provider fill:#a6e3a1,stroke:#313244,stroke-width:2px,color:#11111b,rx:5,ry:5
    classDef aux fill:#f9e2af,stroke:#313244,stroke-width:2px,color:#11111b,rx:5,ry:5

    Client["REST Client (cURL, Postman, Web App)"]:::client --> Controller["LlmController (REST API)"]:::core
    
    subgraph Core ["LLMate Gateway Core"]
        Controller --> Gateway["LlmGateway (Orchestrator)"]:::core
        Gateway --> Filters["LlmRequestFilter Chain"]:::core
        Gateway --> Router["LlmRouter (Routing Engine)"]:::core
    end
    
    subgraph Registry ["Provider Adapter Layer"]
        Router --> Reg["ProviderRegistry"]:::core
        Reg --> OpenAI["OpenAiProviderAdapter"]:::provider
        Reg --> Anthropic["AnthropicProviderAdapter"]:::provider
        Reg --> Ollama["OllamaProviderAdapter"]:::provider
        Reg --> Mistral["MistralProviderAdapter"]:::provider
        Reg --> Compat["12x OpenAiCompatibleAdapters (Groq, DeepSeek, etc.)"]:::provider
    end
    
    Filters --> Resilience["RetryPolicy / Cooldowns / Fallbacks"]:::aux
    Filters --> Metrics["Micrometer (Prometheus Metrics)"]:::aux
```

## Detailed Request Flow

When a request arrives at the API (e.g., `POST /api/v1/chat`), it undergoes the following structured lifecycle:

### 1. Controller Layer (`LlmController`)
The Controller receives the incoming JSON payload (e.g., `ChatRequestDto`). It validates the fundamental structure and maps the DTO into the internal `LlmChatRequest` model. This insulates the internal domain from external API contract changes.

### 2. Gateway Layer (`LlmGateway`)
The `LlmGateway` is the central orchestrator. It executes the Pre-Processing filters, delegates to the router to find the target provider, dispatches the request to the matched provider, and executes Post-Processing filters before returning the normalized `LlmChatResponse`.

```mermaid
sequenceDiagram
    autonumber
    
    box rgb(203, 166, 247, 0.2) Core Gateway Layer
    participant Ctrl as LlmController
    participant GW as LlmGateway
    participant F as Filters
    participant R as LlmRouter
    end
    
    box rgb(166, 227, 161, 0.2) Provider Adapter Layer
    participant P as Provider Adapter
    end
    
    Ctrl->>GW: chat(request)
    GW->>F: apply preProcess(request)
    GW->>R: resolve(request)
    R-->>GW: ProviderResolution (Provider ID + Model)
    GW->>P: execute chat()
    P-->>GW: LlmChatResponse
    GW->>F: apply postProcess(response)
    GW-->>Ctrl: Normalized Response
```

### 3. Routing Engine (`LlmRouter`)
The Router (`LlmRouter`) takes the user-requested `model` string and evaluates it against five sequential strategies:
1. **Alias Match:** Matches against predefined short names in `application.properties` (e.g., `fast` -> `openai/gpt-4o-mini`).
2. **Explicit Format:** Parses `provider/model` formats directly (e.g., `anthropic/claude-3-opus`).
3. **Implicit Match:** Scans the `ProviderRegistry` to see if any provider natively claims the given model.
4. **Fallback Chain:** Tries configured fallback models if the primary encounters a hard failure.
5. **Default Provider:** Falls back to `defaultProvider/defaultModel` if the input is entirely `null`.

### 4. Provider Layer (`LlmProviderAdapter` & `ProviderRegistry`)
Once the target provider is identified (e.g., `openai`), the Gateway retrieves the specific implementation from the `ProviderRegistry`. 
- **Dedicated Starters:** OpenAI, Anthropic, Mistral, and Ollama use official Spring AI Boot Starters.
- **OpenAI-Compatible Adapters:** 12 providers (like DeepSeek, Groq, Perplexity) extend `OpenAiCompatibleProviderAdapter`, reusing OpenAI's interaction schema but directing API calls to custom base URLs and utilizing custom headers/API keys.
- **OpenAI Wire Adapter (`openai-passthrough`):** `OpenAiWireAdapter` talks plain HTTP to an OpenAI-compatible upstream without Spring AI. On `/v1/chat/completions` the caller's body (`wireBody`) is forwarded with `model` rewritten and `x_llmate` removed, and the upstream response body, SSE frames and error body (`LlmException.upstreamBody`, returned by `OpenAiExceptionHandler`) go back unchanged. Retries, cooldowns and fallbacks use the parsed form as for any adapter; a fallback to a non-wire deployment returns the adapted shape.

### 5. Exception Handling (`GlobalExceptionHandler`)
Any exception thrown (e.g., `LlmRateLimitException`, `LlmAuthException`) bubbles up to the `@ControllerAdvice` (`GlobalExceptionHandler`). This layer maps the internal `LlmException` variants into standard HTTP responses (401, 429, 502) and normalizes them into `ErrorDto` format.

## Multi-Model & Multimodal Support

LLMate scales beyond text chat by providing generic data endpoints mapped dynamically to providers capable of multimodal generation.

```mermaid
flowchart LR
    %% Styling Definitions
    classDef root fill:#f38ba8,stroke:#313244,stroke-width:3px,color:#11111b,font-weight:bold
    classDef category fill:#89b4fa,stroke:#313244,stroke-width:2px,color:#11111b,font-weight:bold,rx:10,ry:10
    classDef endpoint fill:#a6e3a1,stroke:#313244,stroke-width:2px,color:#11111b,font-family:monospace,rx:5,ry:5

    Root((LLMate Endpoints)):::root
    
    Root --> Text:::category
    Text --> T1["/api/v1/chat"]:::endpoint
    Text --> T2["/api/v1/chat/stream"]:::endpoint
    
    Root --> Audio:::category
    Audio --> A1["/api/v1/audio/transcribe (Whisper)"]:::endpoint
    Audio --> A2["/api/v1/audio/tts (TTS-1)"]:::endpoint
    
    Root --> Vision:::category
    Vision --> V1["/api/v1/images/generate (DALL-E)"]:::endpoint
    
    Root --> Safety:::category
    Safety --> S1["/api/v1/moderation (OpenAI Mod)"]:::endpoint
    
    Root --> Vectors:::category
    Vectors --> Vec1["/api/v1/embed (nomic, ada)"]:::endpoint
```

The system dynamically queries the provider's `capabilities()` (e.g., `IMAGE_GENERATION`, `AUDIO_TTS`) before dispatching requests, immediately failing fast with a 400 Bad Request if the target provider doesn't support the requested modality.

## Maven Configuration (`pom.xml`) Breakdown

LLMate utilizes **Spring AI 1.0.0-M6**, orchestrated via the `spring-ai-bom`.

1. **Dependency Management:** The POM imports the BOM to unify versions across all Spring AI starters, preventing classpath conflicts.
2. **Starters (`spring-ai-*-spring-boot-starter`):** Includes OpenAI, Anthropic, Ollama, and Mistral. Each starter auto-configures its underlying connection beans conditionally.
3. **Resilience:** the router's own `RetryPolicy`, cooldowns and fallback chains (no Resilience4j); the shared store has its own circuit breaker (`GuardedStore`).
4. **Actuator & Micrometer:** Configured for automatic export of health metrics and Prometheus-scraped endpoint observations.

## Adding a New Provider

Because of LLMate's adapter structure, adding a new AI provider simply involves:
1. Extending `LlmProviderAdapter` (or `OpenAiCompatibleProviderAdapter` if the provider adheres to the standard OpenAI schema).
2. Annotating the class with `@Component` and `@ConditionalOnProperty("llmate.providers.newprovider.enabled")`.
3. Overriding `chatStream()`, `chat()`, and `capabilities()`.

The `ProviderRegistry` will auto-discover the bean at runtime without touching system-level wiring.
