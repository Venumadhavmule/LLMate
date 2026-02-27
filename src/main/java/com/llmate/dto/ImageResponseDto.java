package com.llmate.dto;

import java.util.List;

/**
 * REST DTO for image generation responses.
 */
public class ImageResponseDto {
  private String provider;
  private String model;
  private List<ImageData> data;
  private long created;

  public ImageResponseDto() {
  }

  public ImageResponseDto(String provider, String model, List<ImageData> data, long created) {
    this.provider = provider;
    this.model = model;
    this.data = data;
    this.created = created;
  }

  public String getProvider() {
    return provider;
  }

  public String getModel() {
    return model;
  }

  public List<ImageData> getData() {
    return data;
  }

  public long getCreated() {
    return created;
  }

  public void setProvider(String provider) {
    this.provider = provider;
  }

  public void setModel(String model) {
    this.model = model;
  }

  public void setData(List<ImageData> data) {
    this.data = data;
  }

  public void setCreated(long created) {
    this.created = created;
  }

  public static class ImageData {
    private String url;
    private String b64Json;
    private String revisedPrompt;

    public ImageData() {
    }

    public ImageData(String url, String b64Json, String revisedPrompt) {
      this.url = url;
      this.b64Json = b64Json;
      this.revisedPrompt = revisedPrompt;
    }

    public String getUrl() {
      return url;
    }

    public String getB64Json() {
      return b64Json;
    }

    public String getRevisedPrompt() {
      return revisedPrompt;
    }

    public void setUrl(String url) {
      this.url = url;
    }

    public void setB64Json(String b64Json) {
      this.b64Json = b64Json;
    }

    public void setRevisedPrompt(String revisedPrompt) {
      this.revisedPrompt = revisedPrompt;
    }
  }
}
