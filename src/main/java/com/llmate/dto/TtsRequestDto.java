package com.llmate.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TtsRequestDto {
  private String provider;
  private String model;
  private String input;
  private String voice;
  private Float speed;
  private String responseFormat;
  /** Optional per-request retry budget (LiteLLM {@code num_retries}); null = configured policy. */
  private Integer numRetries;
  /** Optional per-request timeout in seconds (LiteLLM {@code timeout}); null = adapter's own timeouts. */
  private Double timeout;
  /** Optional routing tags (as {@code providerOptions.tags} on chat): restrict the pick of a model group. */
  private java.util.List<String> tags;
}
