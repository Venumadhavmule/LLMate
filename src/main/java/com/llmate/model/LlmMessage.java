package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmMessage {
    private MessageRole role;
    private String content;
    /** Tool calls requested by an assistant message (null / empty = none). */
    private List<LlmToolCall> toolCalls;
    /** For a {@code tool} message: the id of the call it answers. */
    private String toolCallId;
    /** Image URLs (http or data:) attached to a user message. */
    private List<String> images;

    public LlmMessage(MessageRole role, String content) {
        this(role, content, null, null, null);
    }

    public boolean hasToolCalls() {
        return toolCalls != null && !toolCalls.isEmpty();
    }

    public boolean hasImages() {
        return images != null && !images.isEmpty();
    }

    public static LlmMessage system(String content) {
        return new LlmMessage(MessageRole.SYSTEM, content);
    }

    public static LlmMessage user(String content) {
        return new LlmMessage(MessageRole.USER, content);
    }

    public static LlmMessage assistant(String content) {
        return new LlmMessage(MessageRole.ASSISTANT, content);
    }
}
