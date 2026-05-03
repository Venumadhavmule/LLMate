package com.llmate.dto;

import com.llmate.model.LlmMessage;
import com.llmate.model.MessageRole;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChatMessageDto {
    private String role;
    private String content;

    public LlmMessage toModel() {
        MessageRole r = switch (role != null ? role.toLowerCase() : "user") {
            case "system" -> MessageRole.SYSTEM;
            case "assistant" -> MessageRole.ASSISTANT;
            case "tool" -> MessageRole.TOOL;
            default -> MessageRole.USER;
        };
        return new LlmMessage(r, content != null ? content : "");
    }

    public static ChatMessageDto from(LlmMessage m) {
        return new ChatMessageDto(m.getRole().name().toLowerCase(), m.getContent());
    }
}
