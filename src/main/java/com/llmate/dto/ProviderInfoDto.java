package com.llmate.dto;

import com.llmate.model.LlmCapability;
import com.llmate.provider.LlmProviderAdapter;

import java.util.Set;

public record ProviderInfoDto(
        String providerId,
        String displayName,
        Set<LlmCapability> capabilities,
        boolean available
) {
    public static ProviderInfoDto from(LlmProviderAdapter a) {
        return new ProviderInfoDto(
            a.providerId(), a.displayName(), a.capabilities(), a.isAvailable());
    }
}
