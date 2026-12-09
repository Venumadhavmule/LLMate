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
                r.getServedBy(), r.getFallbackDepth(), r.getRetries());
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
