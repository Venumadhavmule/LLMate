package com.llmate.dto;

import com.llmate.model.LlmMessage;
import com.llmate.model.MessageRole;

/**
 * JSON-friendly single message: {"role": "user", "content": "Hello!"}
 */
public record ChatMessageDto(String role, String content) {

    /** Convert incoming JSON DTO → internal model. */
    public LlmMessage toModel() {
        MessageRole r = switch (role != null ? role.toLowerCase() : "user") {
            case "system"    -> MessageRole.SYSTEM;
            case "assistant" -> MessageRole.ASSISTANT;
            case "tool"      -> MessageRole.TOOL;
            default          -> MessageRole.USER;
        };
        return new LlmMessage(r, content != null ? content : "");
    }

    /** Convert internal model → outgoing JSON DTO. */
    public static ChatMessageDto from(LlmMessage m) {
        return new ChatMessageDto(m.role().name().toLowerCase(), m.content());
    }
}
