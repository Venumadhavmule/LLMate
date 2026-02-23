package com.llmate.dto;

import java.util.List;

/**
 * Request body for {@code POST /api/v1/chat} and {@code POST /api/v1/chat/stream}.
 *
 * <h3>Routing examples:</h3>
 * <pre>
 * // Named alias — most common, cleanest way
 * { "model": "fast",    "messages": [{"role":"user","content":"Hello!"}] }
 * { "model": "smart",   "messages": [{"role":"user","content":"Explain recursion"}] }
 * { "model": "local",   "messages": [{"role":"user","content":"Summarize this text"}] }
 *
 * // LiteLLM-style provider/model shorthand
 * { "model": "openai/gpt-4o",                       "messages": [...] }
 * { "model": "anthropic/claude-3-5-sonnet-20241022", "messages": [...] }
 * { "model": "ollama/mistral",                       "messages": [...] }
 *
 * // Explicit provider + model fields
 * { "provider": "openai", "model": "gpt-4o-mini", "messages": [...] }
 *
 * // Default routing (uses llmate.routing.default-* from application.properties)
 * { "messages": [{"role":"user","content":"What is 2+2?"}] }
 *
 * // With system prompt
 * { "model": "smart",
 *   "messages": [
 *     {"role":"system", "content":"You are a helpful Java tutor."},
 *     {"role":"user",   "content":"What is a record?"}
 *   ],
 *   "temperature": 0.5,
 *   "maxTokens": 500
 * }
 * </pre>
 */
public record ChatRequestDto(
        String provider,
        String model,
        List<ChatMessageDto> messages,
        Double temperature,
        Integer maxTokens,
        String tenantId
) {}
