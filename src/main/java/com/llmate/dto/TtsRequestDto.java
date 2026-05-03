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
}
