package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmModerationRequest {
  private String provider;
  private String model;
  private String input;
  /** OpenAI content parts ({@code text} / {@code image_url}) of a multimodal input; {@code input} is then null. */
  private java.util.List<java.util.Map<String, Object>> inputParts;

  public LlmModerationRequest(String provider, String model, String input) {
    this(provider, model, input, null);
  }

  public static LlmModerationRequest of(String provider, String text) {
    return new LlmModerationRequest(provider, null, text);
  }
}
