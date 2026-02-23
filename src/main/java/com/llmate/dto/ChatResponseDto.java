package com.llmate.dto;

import com.llmate.model.LlmChatResponse;

import java.time.Instant;
import java.util.List;

public record ChatResponseDto(
        String id,
        String provider,
        String model,
        String content,                  // Shortcut — content of the first choice
        List<ChatMessageDto> choices,
        UsageDto usage,
        Instant createdAt
) {
    public static ChatResponseDto from(LlmChatResponse r) {
        List<ChatMessageDto> choices = r.choices().stream()
            .map(c -> ChatMessageDto.from(c.message()))
            .toList();
        UsageDto usage = r.usage() != null
            ? new UsageDto(r.usage().promptTokens(),
                           r.usage().completionTokens(),
                           r.usage().totalTokens())
            : null;
        return new ChatResponseDto(
            r.id(), r.provider(), r.model(),
            r.firstContent(),
            choices, usage, r.createdAt()
        );
    }

    public record UsageDto(int promptTokens, int completionTokens, int totalTokens) {}
}
