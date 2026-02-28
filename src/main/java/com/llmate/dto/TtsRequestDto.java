package com.llmate.dto;

/**
 * REST DTO for TTS (text-to-speech) requests.
 */
public class TtsRequestDto {
  private String provider;
  private String model;
  private String input;
  private String voice;
  private Float speed;
  private String responseFormat;

  public TtsRequestDto() {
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

  public String getVoice() {
    return voice;
  }

  public Float getSpeed() {
    return speed;
  }

  public String getResponseFormat() {
    return responseFormat;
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

  public void setVoice(String voice) {
    this.voice = voice;
  }

  public void setSpeed(Float speed) {
    this.speed = speed;
  }

  public void setResponseFormat(String responseFormat) {
    this.responseFormat = responseFormat;
  }
}
