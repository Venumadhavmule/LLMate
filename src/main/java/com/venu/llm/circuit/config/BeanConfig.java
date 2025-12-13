package com.venu.llm.circuit.config;

import java.util.List;

import org.modelmapper.ModelMapper;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.venu.llm.circuit.service.LlmClient;
import com.venu.llm.circuit.service.LlmClientFactory;
import com.venu.llm.circuit.service.impl.LlmClientFactoryImpl;

@Configuration
public class BeanConfig {
	
	@Bean
	ModelMapper modelMapper() {
		
		return new ModelMapper();
	}
	
	@Bean
	LlmClientFactory llmClientFactory(List<LlmClient> clients) {
		return new LlmClientFactoryImpl(clients);
	}
	
	/**
	 * Create ChatClient from the auto-configured ChatClient.Builder.
	 * Spring AI 1.1.0 auto-configures the Builder but not the ChatClient itself.
	 */
	@Bean
	ChatClient chatClient(ChatClient.Builder builder) {
		return builder.build();
	}
}
