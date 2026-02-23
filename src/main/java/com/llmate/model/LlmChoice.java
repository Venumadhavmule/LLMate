package com.llmate.model;

/**
 * One completion choice from the model (most responses have exactly one).
 */
public record LlmChoice(int index, LlmMessage message, String finishReason) {}
