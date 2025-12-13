package com.venu.llm.circuit.enums;

import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public enum LlmProviderEnum {

	GEMINI("gemini"),

	GROQ("groq");
	// later: OPENAI("openai"), OLLAMA("ollama"), ANTHROPIC("anthropic");

	private String name;

}
