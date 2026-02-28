package com.llmate.model;

/**
 * Request to convert text to speech audio.
 *
 * @param provider       target provider (e.g. "openai")
 * @param model          model to use (e.g. "tts-1", "tts-1-hd")
 * @param input          text to convert to speech
 * @param voice          voice to use (e.g. "alloy", "echo", "fable", "onyx",
 *                       "nova", "shimmer")
 * @param speed          playback speed (0.25 to 4.0, default 1.0)
 * @param responseFormat audio format ("mp3", "opus", "aac", "flac", "wav",
 *                       "pcm")
 */
public record LlmTtsRequest(
    String provider,
    String model,
    String input,
    String voice,
    Float speed,
    String responseFormat) {
  public static LlmTtsRequest of(String provider, String text) {
    return new LlmTtsRequest(provider, "tts-1", text, "alloy", 1.0f, "mp3");
  }

  public static LlmTtsRequest of(String provider, String text, String voice) {
    return new LlmTtsRequest(provider, "tts-1", text, voice, 1.0f, "mp3");
  }
}
