package com.llmate.dto;

/**
 * REST DTO for moderation requests.
 */
public class ModerationRequestDto {
  private String provider;
  private String model;
  private String input;

  public ModerationRequestDto() {
  }

  public String getProvider() {
    return provider;
  }

  public String getModel() {
    return model;
  }

  public String getInput() {
    return input;
  }

  public void setProvider(String provider) {
    this.provider = provider;
  }

  public void setModel(String model) {
    this.model = model;
  }

  public void setInput(String input) {
    this.input = input;
  }
}
