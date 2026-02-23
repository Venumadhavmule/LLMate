package com.llmate.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Unified, provider-agnostic chat completion request.
 *
 * <h3>The {@code model} field supports 3 formats:</h3>
 * <pre>
 *   "fast"                         named alias  → resolved from application.properties
 *   "openai/gpt-4o-mini"          LiteLLM-style shorthand → provider + model in one field
 *   model + provider fields set   → explicit routing
 *   null / both null              → uses llmate.routing.default-* fallback
 * </pre>
 *
 * <h3>Example (fluent builder):</h3>
 * <pre>
 * LlmChatRequest request = LlmChatRequest.builder()
 *     .model("smart")                           // alias for Anthropic Claude
 *     .systemMessage("You are a helpful assistant")
 *     .userMessage("Explain quantum entanglement in simple terms")
 *     .temperature(0.7)
 *     .maxTokens(500)
 *     .build();
 * </pre>
 */
public record LlmChatRequest(
        String provider,
        String model,
        List<LlmMessage> messages,
        Double temperature,
        Integer maxTokens,
        Map<String, Object> providerOptions,  // Escape hatch for provider-specific params
        String tenantId
) {
    public LlmChatRequest {
        Objects.requireNonNull(messages, "messages must not be null");
        messages = List.copyOf(messages);
        providerOptions = providerOptions != null ? Map.copyOf(providerOptions) : Map.of();
    }

    /** Returns a copy with overridden provider + model (used internally by the router). */
    public LlmChatRequest withProviderAndModel(String resolvedProvider, String resolvedModel) {
        return new LlmChatRequest(resolvedProvider, resolvedModel, messages,
                temperature, maxTokens, providerOptions, tenantId);
    }

    // ── Fluent Builder ────────────────────────────────────────

    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private String provider;
        private String model;
        private final List<LlmMessage> messages = new ArrayList<>();
        private Double temperature              = 0.7;
        private Integer maxTokens               = 1000;
        private Map<String, Object> providerOptions = Map.of();
        private String tenantId;

        public Builder provider(String v)               { this.provider = v;         return this; }
        public Builder model(String v)                  { this.model = v;            return this; }
        public Builder temperature(double v)            { this.temperature = v;      return this; }
        public Builder maxTokens(int v)                 { this.maxTokens = v;        return this; }
        public Builder tenantId(String v)               { this.tenantId = v;         return this; }
        public Builder providerOptions(Map<String,Object> v) { this.providerOptions = v; return this; }

        public Builder message(LlmMessage m) {
            this.messages.add(m); return this;
        }
        public Builder messages(List<LlmMessage> list) {
            this.messages.addAll(list); return this;
        }
        public Builder systemMessage(String text)  { return message(LlmMessage.system(text)); }
        public Builder userMessage(String text)    { return message(LlmMessage.user(text)); }
        public Builder assistantMessage(String text) { return message(LlmMessage.assistant(text)); }

        public LlmChatRequest build() {
            if (messages.isEmpty()) {
                throw new IllegalStateException("LlmChatRequest must have at least one message");
            }
            return new LlmChatRequest(provider, model, messages,
                    temperature, maxTokens, providerOptions, tenantId);
        }
    }
}
