package com.llmate.model;

/**
 * Response from a text-to-speech request.
 *
 * @param provider provider used
 * @param model    model used
 * @param audio    raw audio bytes
 * @param format   audio format (e.g. "mp3", "wav")
 */
public record LlmTtsResponse(
    String provider,
    String model,
    byte[] audio,
    String format) {
}
