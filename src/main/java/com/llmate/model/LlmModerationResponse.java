package com.llmate.model;

import java.util.Map;

/**
 * Response from a content moderation request.
 *
 * @param provider   provider used
 * @param model      model used
 * @param flagged    true if the content was flagged
 * @param categories map of category -> flagged (e.g. "hate"->true,
 *                   "violence"->false)
 * @param scores     map of category -> confidence score (0.0-1.0)
 */
public record LlmModerationResponse(
    String provider,
    String model,
    boolean flagged,
    Map<String, Boolean> categories,
    Map<String, Double> scores) {
}
