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

    public LlmChatRequest withProviderAndModel(String resolvedProvider, String resolvedModel) {
        LlmChatRequest copy = new LlmChatRequest();
        copy.setProvider(resolvedProvider);
        copy.setModel(resolvedModel);
        copy.setMessages(new ArrayList<>(this.messages));
        copy.setTemperature(this.temperature);
        copy.setMaxTokens(this.maxTokens);
        copy.setProviderOptions(this.providerOptions != null ? Map.copyOf(this.providerOptions) : Map.of());
        copy.setTenantId(this.tenantId);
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

        public Builder provider(String v) {
            this.provider = v;
            return this;
        }

        public Builder model(String v) {
            this.model = v;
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
                    temperature, maxTokens, Map.copyOf(providerOptions), tenantId);
        }
    }
}
