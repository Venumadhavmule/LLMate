package com.llmate.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ImageRequestDto {
  private String provider;
  private String model;
  private String prompt;
  private Integer n;
  private String size;
  private String quality;
  private String style;
  @Builder.Default
  private Map<String, Object> options = Map.of();
  /** Optional per-request retry budget (LiteLLM {@code num_retries}); null = configured policy. */
  private Integer numRetries;
  /** Optional per-request timeout in seconds (LiteLLM {@code timeout}); null = adapter's own timeouts. */
  private Double timeout;
  /** Optional routing tags (as {@code providerOptions.tags} on chat): restrict the pick of a model group. */
  private java.util.List<String> tags;
}
