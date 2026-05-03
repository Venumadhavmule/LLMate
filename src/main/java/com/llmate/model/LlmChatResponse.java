package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmChatResponse {
    private String id;
    private String provider;
    private String model;
    private List<LlmChoice> choices;
    private LlmUsage usage;
    private Instant createdAt;

    public String firstContent() {
        if (choices == null || choices.isEmpty())
            return "";
        LlmMessage msg = choices.get(0).getMessage();
        return msg != null ? msg.getContent() : "";
    }

    public String finishReason() {
        if (choices == null || choices.isEmpty())
            return null;
        return choices.get(0).getFinishReason();
    }
}
