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
}
