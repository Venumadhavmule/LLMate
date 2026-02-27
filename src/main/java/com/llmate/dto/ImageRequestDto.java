package com.llmate.dto;

import java.util.Map;

/**
 * REST DTO for image generation requests.
 */
public class ImageRequestDto {
  private String provider;
  private String model;
  private String prompt;
  private Integer n;
  private String size;
  private String quality;
  private String style;
  private Map<String, Object> options;

  public ImageRequestDto() {
  }

  public String getProvider() {
    return provider;
  }

  public String getModel() {
    return model;
  }

  public String getPrompt() {
    return prompt;
  }

  public Integer getN() {
    return n;
  }

  public String getSize() {
    return size;
  }

  public String getQuality() {
    return quality;
  }

  public String getStyle() {
    return style;
  }

  public Map<String, Object> getOptions() {
    return options;
  }

  public void setProvider(String provider) {
    this.provider = provider;
  }

  public void setModel(String model) {
    this.model = model;
  }

  public void setPrompt(String prompt) {
    this.prompt = prompt;
  }

  public void setN(Integer n) {
    this.n = n;
  }

  public void setSize(String size) {
    this.size = size;
  }

  public void setQuality(String quality) {
    this.quality = quality;
  }

  public void setStyle(String style) {
    this.style = style;
  }

  public void setOptions(Map<String, Object> options) {
    this.options = options;
  }
}
