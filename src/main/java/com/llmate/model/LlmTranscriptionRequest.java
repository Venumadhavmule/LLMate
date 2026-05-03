package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.core.io.Resource;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmTranscriptionRequest {
  private String provider;
  private String model;
  private Resource audioResource;
  private String language;
  private String prompt;
  private String responseFormat;
  private Float temperature;

  public static LlmTranscriptionRequest of(String provider, Resource audio) {
    return new LlmTranscriptionRequest(provider, "whisper-1", audio, null, null, "json", null);
  }
}
