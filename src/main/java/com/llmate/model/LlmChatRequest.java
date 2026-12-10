package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class LlmChatRequest {
    private String provider;
    private String model;
    private List<LlmMessage> messages = new ArrayList<>();
    private Double temperature = 0.7;
    private Integer maxTokens = 4096;
    private Map<String, Object> providerOptions = Map.of();
    private String tenantId;
    /** Optional sampling / identity parameters; null = provider default. */
    private Double topP;
    private List<String> stop;
    private Integer seed;
    private String user;
    /** {@code json_object} or {@code json_schema} (null = text) and, for the latter, the JSON schema; {@code low|medium|high}. */
    private String responseFormat;
    private String responseSchema;
    private String reasoningEffort;
    /** OpenAI-format tool definitions ({@code {type:function, function:{name, description, parameters}}}) and tool_choice. */
    private List<Map<String, Object>> tools;
    private Object toolChoice;
    /** Set by the complexity router ({@code simple}, {@code medium}...); null when it did not route the call. */
    private String complexityTier;
    /**
     * The caller's own JSON body when the request came from {@code /v1/chat/completions}; a wire deployment forwards it
     * (with the rewrites of the plan) instead of mapping the request. Null for native requests. Not part of the cache key.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Map<String, Object> wireBody;
    /** {@code String.valueOf(messages)} when {@link #wireBody} was attached: detects messages changed by a filter. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String wireMessagesSnapshot;

    public LlmChatRequest(String provider, String model, List<LlmMessage> messages, Double temperature,
                          Integer maxTokens, Map<String, Object> providerOptions, String tenantId) {
        this.provider = provider;
        this.model = model;
        this.messages = messages;
        this.temperature = temperature;
        this.maxTokens = maxTokens;
        this.providerOptions = providerOptions;
        this.tenantId = tenantId;
    }

    public LlmChatRequest withProviderAndModel(String resolvedProvider, String resolvedModel) {
        LlmChatRequest copy = new LlmChatRequest();
        copy.setProvider(resolvedProvider);
        copy.setModel(resolvedModel);
        copy.setMessages(new ArrayList<>(this.messages));
        copy.setTemperature(this.temperature);
        copy.setMaxTokens(this.maxTokens);
        copy.setProviderOptions(this.providerOptions != null ? Map.copyOf(this.providerOptions) : Map.of());
        copy.setTenantId(this.tenantId);
        copy.setTopP(this.topP);
        copy.setStop(this.stop == null ? null : List.copyOf(this.stop));
        copy.setSeed(this.seed);
        copy.setUser(this.user);
        copy.setResponseFormat(this.responseFormat);
        copy.setResponseSchema(this.responseSchema);
        copy.setReasoningEffort(this.reasoningEffort);
        copy.setTools(this.tools);
        copy.setToolChoice(this.toolChoice);
        copy.setComplexityTier(this.complexityTier);
        copy.setWireBody(this.wireBody);
        copy.setWireMessagesSnapshot(this.wireMessagesSnapshot);
        return copy;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String provider;
        private String model;
        private final List<LlmMessage> messages = new ArrayList<>();
        private Double temperature = 0.7;
        private Integer maxTokens = 4096;
        private Map<String, Object> providerOptions = Map.of();
        private String tenantId;
        private Double topP;
        private List<String> stop;
        private Integer seed;
        private String user;
        private String responseFormat;
        private String responseSchema;
        private String reasoningEffort;
        private List<Map<String, Object>> tools;
        private Object toolChoice;

        public Builder tools(List<Map<String, Object>> v) {
            this.tools = v;
            return this;
        }

        public Builder toolChoice(Object v) {
            this.toolChoice = v;
            return this;
        }

        public Builder responseFormat(String v) {
            this.responseFormat = v;
            return this;
        }

        public Builder responseSchema(String v) {
            this.responseSchema = v;
            return this;
        }

        public Builder reasoningEffort(String v) {
            this.reasoningEffort = v;
            return this;
        }

        public Builder topP(Double v) {
            this.topP = v;
            return this;
        }

        public Builder stop(List<String> v) {
            this.stop = v;
            return this;
        }

        public Builder seed(Integer v) {
            this.seed = v;
            return this;
        }

        public Builder user(String v) {
            this.user = v;
            return this;
        }

        public Builder provider(String v) {
            this.provider = v;
            return this;
        }

        public Builder model(String v) {
            this.model = v;
            return this;
        }

        /** Leaves temperature and max tokens unset (null) instead of the 0.7 / 4096 defaults (OpenAI mode: the provider decides). */
        public Builder noSamplingDefaults() {
            this.temperature = null;
            this.maxTokens = null;
            return this;
        }

        public Builder temperature(double v) {
            this.temperature = v;
            return this;
        }

        public Builder maxTokens(int v) {
            this.maxTokens = v;
            return this;
        }

        public Builder tenantId(String v) {
            this.tenantId = v;
            return this;
        }

        public Builder providerOptions(Map<String, Object> v) {
            this.providerOptions = v;
            return this;
        }

        public Builder message(LlmMessage m) {
            this.messages.add(m);
            return this;
        }

        public Builder messages(List<LlmMessage> list) {
            this.messages.addAll(list);
            return this;
        }

        public Builder systemMessage(String text) {
            return message(LlmMessage.system(text));
        }

        public Builder userMessage(String text) {
            return message(LlmMessage.user(text));
        }

        public Builder assistantMessage(String text) {
            return message(LlmMessage.assistant(text));
        }

        public LlmChatRequest build() {
            if (messages.isEmpty()) {
                throw new IllegalStateException("LlmChatRequest must have at least one message");
            }
            return new LlmChatRequest(provider, model, new ArrayList<>(messages),
                    temperature, maxTokens, Map.copyOf(providerOptions), tenantId, topP,
                    stop == null ? null : List.copyOf(stop), seed, user, responseFormat, responseSchema, reasoningEffort, tools, toolChoice, null, null, null);
        }
    }
}
