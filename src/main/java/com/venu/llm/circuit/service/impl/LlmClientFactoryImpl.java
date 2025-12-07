package com.venu.llm.circuit.service.impl;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import com.venu.llm.circuit.enums.LlmProviderEnum;
import com.venu.llm.circuit.exception.LlmProviderNotSupportedException;
import com.venu.llm.circuit.service.LlmClient;
import com.venu.llm.circuit.service.LlmClientFactory;

public class LlmClientFactoryImpl implements LlmClientFactory {

	private final Map<LlmProviderEnum, LlmClient> clientMap = new EnumMap<>(LlmProviderEnum.class);

	public LlmClientFactoryImpl(List<LlmClient> clients) {
		for (LlmClient client : clients) {
			clientMap.put(client.provider(), client);
		}
	}

	@Override
	public LlmClient getClient(LlmProviderEnum provider) {
		LlmClient client = clientMap.get(provider);

		if (client == null) {
			throw new LlmProviderNotSupportedException(provider);
		}
		return client;
	}

}
