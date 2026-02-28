package com.llmate.model;

import org.springframework.core.io.Resource;

/**
 * Request to transcribe audio to text.
 *
 * @param provider       target provider (e.g. "openai")
 * @param model          model to use (e.g. "whisper-1")
 * @param audioResource  audio file resource
 * @param language       ISO-639-1 language code (optional, e.g. "en")
 * @param prompt         optional prompt to guide transcription
 * @param responseFormat output format: "json", "text", "srt", "verbose_json",
 *                       "vtt"
 * @param temperature    sampling temperature (0-1)
 */
public record LlmTranscriptionRequest(
    String provider,
    String model,
    Resource audioResource,
    String language,
    String prompt,
    String responseFormat,
    Float temperature) {
  public static LlmTranscriptionRequest of(String provider, Resource audio) {
    return new LlmTranscriptionRequest(provider, "whisper-1", audio, null, null, "json", null);
  }
}
