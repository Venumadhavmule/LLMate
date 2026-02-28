package com.llmate.model;

import java.util.Map;

/**
 * Request to generate images from a text prompt.
 *
 * @param provider target provider (e.g. "openai")
 * @param prompt   text description of the desired image
 * @param model    model to use (e.g. "dall-e-3", "dall-e-2")
 * @param n        number of images to generate (1-10)
 * @param size     image dimensions (e.g. "1024x1024", "512x512")
 * @param quality  image quality ("standard" or "hd")
 * @param style    image style ("vivid" or "natural")
 * @param options  provider-specific options
 */
public record LlmImageRequest(
    String provider,
    String prompt,
    String model,
    Integer n,
    String size,
    String quality,
    String style,
    Map<String, Object> options) {
  public static LlmImageRequest of(String provider, String prompt) {
    return new LlmImageRequest(provider, prompt, null, 1, "1024x1024", "standard", "vivid", Map.of());
  }

  public static LlmImageRequest of(String provider, String model, String prompt) {
    return new LlmImageRequest(provider, prompt, model, 1, "1024x1024", "standard", "vivid", Map.of());
  }
}
