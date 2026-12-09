package com.llmate.dto;

import com.llmate.model.LlmChatResponse;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChatResponseDto {
    private String id;
    private String provider;
    private String model;
    private String content;
    private List<ChatMessageDto> choices;
    private UsageDto usage;
    private Instant createdAt;
    /** "provider/model" that served the request. */
    private String servedBy;
    /** Fallback targets used before success. */
    private int fallbackDepth;
    /** Retries spent. */
    private int retries;
    /** Cost of the call (null when the serving model is unpriced). */
    private Double cost;
    /** Routing outcome; present only when asked ({@code providerOptions.include_routing=true} or {@code llmate.routing.expose-decision}). */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private java.util.Map<String, Object> routing;

    /** The routing summary of a response: what the {@code x-llmate-*} headers carry, as one object. */
    public static java.util.Map<String, Object> routingOf(LlmChatResponse r) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("modelGroup", r.getModelGroup());
        m.put("servedBy", r.getServedBy());
        m.put("attempted", r.getAttempted() == null ? java.util.List.of() : r.getAttempted());
        m.put("retries", r.getRetries());
        m.put("fallbackDepth", r.getFallbackDepth());
        m.put("durationMs", r.getDurationMs());
        if (r.getCost() != null) {
            m.put("cost", r.getCost());
        }
        if (r.getSavings() != null) {
            m.put("savings", r.getSavings());
        }
        if (r.getCandidates() != null) {
            m.put("strategy", r.getStrategy());
            m.put("candidates", r.getCandidates());
        }
        if (r.isCacheHit()) {
            m.put("cacheHit", true);
        }
        return m;
    }

    public static ChatResponseDto from(LlmChatResponse r) {
        List<ChatMessageDto> choices = r.getChoices().stream()
                .map(c -> ChatMessageDto.from(c.getMessage()))
                .collect(Collectors.toList());

        UsageDto usage = r.getUsage() != null
                ? new UsageDto(r.getUsage().getPromptTokens(),
                        r.getUsage().getCompletionTokens(),
                        r.getUsage().getTotalTokens())
                : null;

        return new ChatResponseDto(
                r.getId(), r.getProvider(), r.getModel(),
                r.firstContent(),
                choices, usage, r.getCreatedAt(),
                r.getServedBy(), r.getFallbackDepth(), r.getRetries(), r.getCost(), null);
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class UsageDto {
        private int promptTokens;
        private int completionTokens;
        private int totalTokens;
    }
}
