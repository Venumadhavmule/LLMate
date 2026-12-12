package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmTranscriptionResponse {
  private String provider;
  private String model;
  private String text;
  private String language;
  private Double duration;
  private List<Segment> segments;
  /** Token usage when the provider bills by token (gpt-4o-transcribe); null for per-second models (whisper). */
  private TokenUsage tokenUsage;

  public LlmTranscriptionResponse(String provider, String model, String text, String language, Double duration,
      List<Segment> segments) {
    this(provider, model, text, language, duration, segments, null);
  }

  /** Input tokens split into audio and text, and the output tokens. */
  public record TokenUsage(long audioTokens, long textTokens, long outputTokens) { }

  @Data
  @Builder
  @NoArgsConstructor
  @AllArgsConstructor
  public static class Segment {
    private int id;
    private double start;
    private double end;
    private String text;
  }
}
