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

    /** "provider/model" that finally served the request (set by the gateway). */
    private String servedBy;
    /** Number of fallback targets used before success (0 = the primary served it). */
    private int fallbackDepth;
    /** Retries spent on the serving target and on failed targets before it. */
    private int retries;
    /** Every "provider/model" target tried, in order (the last one served, unless the call failed). */
    private List<String> attempted;

    public LlmChatResponse(String id, String provider, String model, List<LlmChoice> choices,
            LlmUsage usage, Instant createdAt) {
        this(id, provider, model, choices, usage, createdAt, null, 0, 0, null);
    }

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
