package com.llmate.model;

/**
 * Request to moderate content for safety.
 *
 * @param provider target provider (e.g. "openai", "mistral")
 * @param model    model to use (e.g. "omni-moderation-latest",
 *                 "text-moderation-stable")
 * @param input    text content to moderate
 */
public record LlmModerationRequest(
    String provider,
    String model,
    String input) {
  public static LlmModerationRequest of(String provider, String text) {
    return new LlmModerationRequest(provider, null, text);
  }
}
