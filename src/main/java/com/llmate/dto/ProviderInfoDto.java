package com.llmate.dto;

import com.llmate.model.LlmCapability;
import com.llmate.provider.LlmProviderAdapter;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Set;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProviderInfoDto {
    private String providerId;
    private String displayName;
    private Set<LlmCapability> capabilities;
    private boolean available;

    public static ProviderInfoDto from(LlmProviderAdapter a) {
        return new ProviderInfoDto(
                a.providerId(), a.displayName(), a.capabilities(), a.isAvailable());
    }
}
