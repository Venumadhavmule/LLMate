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
public class ImageResponseDto {
  private String provider;
  private String model;
  private List<ImageData> data;
  private long created;

  @Data
  @Builder
  @NoArgsConstructor
  @AllArgsConstructor
  public static class ImageData {
    private String url;
    private String b64Json;
    private String revisedPrompt;
  }
}
