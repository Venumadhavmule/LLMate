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
}
