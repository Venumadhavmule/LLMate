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
public class LlmImageResponse {
  private String provider;
  private String model;
  private List<GeneratedImage> images;
  private Instant createdAt;

  @Data
  @Builder
  @NoArgsConstructor
  @AllArgsConstructor
  public static class GeneratedImage {
    private String url;
    private String b64Json;
    private String revisedPrompt;
  }
}
