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

  public static LlmImageRequest of(String provider, String prompt) {
    return new LlmImageRequest(provider, prompt, null, 1, "1024x1024", "standard", "vivid", Map.of());
  }

  public static LlmImageRequest of(String provider, String model, String prompt) {
    return new LlmImageRequest(provider, prompt, model, 1, "1024x1024", "standard", "vivid", Map.of());
  }
}
