package com.llmate.model;

import java.time.Instant;
import java.util.List;

/**
 * Response from an image generation request.
 *
 * @param provider  provider that generated the images
 * @param model     model used
 * @param images    list of generated images
 * @param createdAt timestamp
 */
public record LlmImageResponse(
    String provider,
    String model,
    List<GeneratedImage> images,
    Instant createdAt) {
  /**
   * A single generated image.
   *
   * @param url           URL to the generated image (if available)
   * @param b64Json       base64-encoded image data (if available)
   * @param revisedPrompt the revised prompt used (DALL-E 3 rewrites prompts)
   */
  public record GeneratedImage(
      String url,
      String b64Json,
      String revisedPrompt) {
  }
}
