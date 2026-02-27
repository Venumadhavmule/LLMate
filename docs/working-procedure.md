# LLMate Working Procedure and Architecture

This document describes the internal architecture, request lifecycle, and component structure of the LLMate Universal AI Gateway. It is intended as a core reference for contributors and users to understand how requests are orchestrated efficiently.

## Architecture Overview

LLMate acts as a transparent proxy and intelligent router between your REST clients and multiple LLM providers (both local and cloud-based).

```mermaid
flowchart LR
    Client["REST Client"] --> Controller["LlmController"]
    Controller --> Gateway["LlmGateway"]
    Gateway --> Filters["LlmRequestFilter"]
    Gateway --> Router["LlmRouter"]
    Router --> Registry["ProviderRegistry"]
    Registry --> OpenAI["OpenAI"]
    Registry --> Anthropic["Anthropic"]
    Registry --> Ollama["Ollama"]
    Registry --> Mistral["Mistral AI"]
    Registry --> Groq["Groq"]
    Registry --> DeepSeek["DeepSeek"]
    Registry --> More["+ 10 more..."]
    Gateway --> Resilience["Resilience4j"]
```

## Request Lifecycle (Working Procedure)

When a REST client sends a request to one of the LLMate endpoints, the following orchestrated sequence occurs:

```mermaid
sequenceDiagram
    participant C as Client
    participant Ctrl as LlmController
    participant GW as LlmGateway
    participant F as Filters
    participant R as LlmRouter
    participant PR as ProviderRegistry
    participant P as Provider Adapter
    
    C->>Ctrl: POST /api/v1/chat
    Ctrl->>GW: gateway.chat(request)
    GW->>F: preProcess filters
    GW->>R: router.resolve(request)
    R->>PR: find provider
    R-->>GW: ProviderResolution
    GW->>P: provider.chat(request)
    P-->>GW: LlmChatResponse
    GW->>F: postProcess filters
    GW-->>Ctrl: response
    Ctrl-->>C: JSON response
```

### Steps Detailed:
1. **Controller Layer**: Intercepts HTTP APIs (e.g. `POST /api/v1/chat`, `/api/v1/embed`, `/api/v1/images/generate`).
2. **Gateway**: `LlmGateway` initializes the system orchestration pipeline.
3. **Pre-Processing Filters**: Any `LlmRequestFilter` logic gets applied (for auditing, authentication, metric tracking).
4. **Router**: Resolves the target provider and model string defined either in explicit request fields or mapped aliases (e.g. interpreting the alias `smart` to route as `anthropic/claude-3-5-sonnet-20241022`).
5. **Provider Registry**: Retrieves the exact initialized `LlmProviderAdapter` interface instance required for the target provider.
6. **Provider Execution**: Translates the LLMate generic capabilities into the specific provider's payload (OpenAI, Anthropic, Mistral, Ollama, etc.) running behind the scenes.
7. **Post-Processing Filters**: Emits completion metrics, logs latency, usage tokens, and final statuses to systems like Prometheus.
8. **Client Response**: Relays a harmonized JSON format back to the REST Client regardless of which LLM executed the procedure.

## Core Capabilities Managed

- **Chat & Streaming**: Seamless Server-Sent Event (SSE) token processing logic.
- **Embeddings**: Connecting raw texts to vector endpoints supported by `text-embedding-3-small` or `nomic-embed-text`.
- **Multimodal Extensions**: Supporting advanced DALL-E 3 Image Generations, Whisper Audio Transcriptions, TTS, and OpenAI Content Moderations.
- **Memory & Tools**: Includes natively managed conversational histories (`LlmChatMemoryService`) and functional Spring AI callbacks (`LlmToolCallingService`).
- **Resilience**: Utilizing Resilience4j, the Gateway ensures circuit breakers and retries seamlessly fall back safely when models or HTTP layers suffer random outage drops.

## Project Architectural Map

```text
llm-circuit-service/
├── src/main/java/com/llmate/
│   ├── LLMateApplication.java            # Boot entrypoint (exclude DataSources)
│   ├── config/                           # @ConfigurationProperties & Health Indicators
│   ├── controller/                       # REST API mappings exposed to clients
│   ├── dto/                              # Standardized Data Transfer Objects
│   ├── filter/                           # Pre/Post interceptor chains (Metrics, Logging)
│   ├── gateway/                          # Main Application entry point & orchestration
│   ├── model/                            # Internal abstractions (Capabilities, Chat Streams)
│   ├── provider/                         # All 16+ LLM Adapter Implementations (OpenAI, Anthropic)
│   ├── routing/                          # Priority resolution logic (Defaults -> Aliases -> Explicit)
│   ├── memory/                           # Chat History Sessions (In-Memory/Database)
│   ├── tool/                             # RAG function mappings and utilities
│   └── resources/
│       └── application.properties        # Env configuration mappings + Aliases setups
```
