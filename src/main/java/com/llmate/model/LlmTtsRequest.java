package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmTtsRequest {
  private String provider;
  private String model;
  private String input;
  private String voice;
  private Float speed;
  private String responseFormat;

  public static LlmTtsRequest of(String provider, String text) {
    return new LlmTtsRequest(provider, "tts-1", text, "alloy", 1.0f, "mp3");
  }

  public static LlmTtsRequest of(String provider, String text, String voice) {
    return new LlmTtsRequest(provider, "tts-1", text, voice, 1.0f, "mp3");
  }
}
