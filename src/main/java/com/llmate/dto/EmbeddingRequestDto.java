package com.llmate.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EmbeddingRequestDto {
        private String provider;
        private String model;
        private List<String> inputs;
        private String tenantId;
  /** Optional per-request retry budget (LiteLLM {@code num_retries}); null = configured policy. */
  private Integer numRetries;
  /** Optional per-request timeout in seconds (LiteLLM {@code timeout}); null = adapter's own timeouts. */
  private Double timeout;
  /** Optional routing tags (as {@code providerOptions.tags} on chat): restrict the pick of a model group. */
  private java.util.List<String> tags;
  /** Optional session id: pins the session to one deployment of the group (as {@code sessionId} on chat). */
  private String sessionId;
}
