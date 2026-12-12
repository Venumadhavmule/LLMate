package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmModerationResponse {
    private String provider;
    private String model;
    private boolean flagged;
    private Map<String, Boolean> categories;
    private Map<String, Double> scores;
    /** OpenAI {@code category_applied_input_types} as the upstream sent it ({@code text} / {@code image} per category); null if absent. */
    private Map<String, java.util.List<String>> appliedInputTypes;

    public LlmModerationResponse(String provider, String model, boolean flagged, Map<String, Boolean> categories,
            Map<String, Double> scores) {
        this(provider, model, flagged, categories, scores, null);
    }
}
