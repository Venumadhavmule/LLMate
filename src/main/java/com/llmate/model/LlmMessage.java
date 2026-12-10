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
    /** Audio clips attached to a user message, as {@code data:audio/<format>;base64,...} URLs. */
    private List<String> audio;
    /** Video URLs (http, gs:// or data:) attached to a user message. */
    private List<String> video;
    /** Assistant message only: the model's refusal text (OpenAI {@code message.refusal}); null when none. */
    private String refusal;

    public LlmMessage(MessageRole role, String content, List<LlmToolCall> toolCalls, String toolCallId, List<String> images,
                      List<String> audio, List<String> video) {
        this(role, content, toolCalls, toolCallId, images, audio, video, null);
    }

    public LlmMessage(MessageRole role, String content, List<LlmToolCall> toolCalls, String toolCallId, List<String> images,
                      List<String> audio) {
        this(role, content, toolCalls, toolCallId, images, audio, null, null);
    }

    public LlmMessage(MessageRole role, String content, List<LlmToolCall> toolCalls, String toolCallId, List<String> images) {
        this(role, content, toolCalls, toolCallId, images, null, null, null);
    }

    public LlmMessage(MessageRole role, String content) {
        this(role, content, null, null, null, null, null, null);
    }

    public boolean hasToolCalls() {
        return toolCalls != null && !toolCalls.isEmpty();
    }

    public boolean hasImages() {
        return images != null && !images.isEmpty();
    }

    public boolean hasAudio() {
        return audio != null && !audio.isEmpty();
    }

    public boolean hasVideo() {
        return video != null && !video.isEmpty();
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
