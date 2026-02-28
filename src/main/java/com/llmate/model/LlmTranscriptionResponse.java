package com.llmate.model;

import java.util.List;

/**
 * Response from an audio transcription request.
 *
 * @param provider provider used
 * @param model    model used
 * @param text     full transcribed text
 * @param language detected language
 * @param duration audio duration in seconds
 * @param segments word/segment-level detail (if verbose_json)
 */
public record LlmTranscriptionResponse(
    String provider,
    String model,
    String text,
    String language,
    Double duration,
    List<Segment> segments) {
  public record Segment(
      int id,
      double start,
      double end,
      String text) {
  }
}
