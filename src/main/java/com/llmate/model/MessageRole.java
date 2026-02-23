package com.llmate.model;

/**
 * Role of a participant in an LLM conversation.
 */
public enum MessageRole {
    SYSTEM,     // Instructions / persona
    USER,       // Human turn
    ASSISTANT,  // Model turn
    TOOL        // Tool/function call result
}
