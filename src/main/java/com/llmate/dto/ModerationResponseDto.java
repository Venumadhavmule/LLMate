package com.llmate.dto;

import java.util.Map;

/**
 * REST DTO for moderation responses.
 */
public class ModerationResponseDto {
  private String provider;
  private String model;
  private boolean flagged;
  private Map<String, Boolean> categories;
  private Map<String, Double> scores;

  public ModerationResponseDto() {
  }

  public ModerationResponseDto(String provider, String model, boolean flagged,
      Map<String, Boolean> categories, Map<String, Double> scores) {
    this.provider = provider;
    this.model = model;
    this.flagged = flagged;
    this.categories = categories;
    this.scores = scores;
  }

  public String getProvider() {
    return provider;
  }

  public String getModel() {
    return model;
  }

  public boolean isFlagged() {
    return flagged;
  }

  public Map<String, Boolean> getCategories() {
    return categories;
  }

  public Map<String, Double> getScores() {
    return scores;
  }

  public void setProvider(String provider) {
    this.provider = provider;
  }

  public void setModel(String model) {
    this.model = model;
  }

  public void setFlagged(boolean flagged) {
    this.flagged = flagged;
  }

  public void setCategories(Map<String, Boolean> categories) {
    this.categories = categories;
  }

  public void setScores(Map<String, Double> scores) {
    this.scores = scores;
  }
}
