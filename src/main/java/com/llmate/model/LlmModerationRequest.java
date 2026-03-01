package com.llmate.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmModerationRequest {
  private String provider;
  private String model;
  private String input;

  public static LlmModerationRequest of(String provider, String text) {
    return new LlmModerationRequest(provider, null, text);
  }
}
