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
}
