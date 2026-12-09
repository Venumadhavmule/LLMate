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
public class ChatRequestDto {
        private String provider;
        private String model;
        private List<ChatMessageDto> messages;
        private Double temperature;
        private Integer maxTokens;
        private String tenantId;
        /** Provider-specific / router options, e.g. mock_failure (only with llmate.testing.mocks-enabled). */
        private java.util.Map<String, Object> providerOptions;
        /** Per-request cache controls (no-cache, no-store, ttl, s-maxage, namespace, use); same as {@code providerOptions.cache}, which wins. */
        private java.util.Map<String, Object> cache;
        /** Ask for the routing summary: {@code routing} object on /chat, final {@code llmate-routing} event on streams. Same as {@code providerOptions.include_routing}. */
        private Boolean includeRouting;
}
