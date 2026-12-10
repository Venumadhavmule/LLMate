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
public class LlmImageRequest {
  private String provider;
  private String prompt;
  private String model;
  private Integer n;
  private String size;
  private String quality;
  private String style;
  @Builder.Default
  private Map<String, Object> options = Map.of();
  /** The caller's body of {@code /v1/images/generations}: an {@code openai-passthrough} deployment forwards it as is (model replaced). Null otherwise. */
  private Map<String, Object> wireBody;

  public LlmImageRequest(String provider, String prompt, String model, Integer n, String size, String quality,
      String style, Map<String, Object> options) {
    this(provider, prompt, model, n, size, quality, style, options, null);
  }

  public static LlmImageRequest of(String provider, String prompt) {
    return new LlmImageRequest(provider, prompt, null, 1, "1024x1024", "standard", "vivid", Map.of());
  }

  public static LlmImageRequest of(String provider, String model, String prompt) {
    return new LlmImageRequest(provider, prompt, model, 1, "1024x1024", "standard", "vivid", Map.of());
  }
}
