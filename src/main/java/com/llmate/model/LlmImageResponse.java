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
  /** The upstream body of a raw call (with {@code usage}), returned to the caller as is; null for adapted answers. */
  private java.util.Map<String, Object> wireBody;

  public LlmImageResponse(String provider, String model, List<GeneratedImage> images, Instant createdAt) {
    this(provider, model, images, createdAt, null);
  }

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
