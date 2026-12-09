package com.llmate.model;

/** A tool call requested by the model: {@code arguments} is the JSON text the model produced. */
public record LlmToolCall(String id, String name, String arguments) {
}
