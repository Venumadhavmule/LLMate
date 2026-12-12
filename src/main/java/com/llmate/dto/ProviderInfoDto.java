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
    /** Targets of this provider currently cooling down (key to remaining ms); empty when cooldowns are off. */
    private java.util.Map<String, Long> coolingDown = java.util.Map.of();
    /** Spend window of this provider's budget ({@code limit, period, spent, remaining}); absent without a budget. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private java.util.Map<String, Object> budget;

    public ProviderInfoDto(String providerId, String displayName, Set<LlmCapability> capabilities, boolean available,
                           java.util.Map<String, Long> coolingDown) {
        this(providerId, displayName, capabilities, available, coolingDown, null);
    }

    public ProviderInfoDto withBudget(java.util.Map<String, Object> budget) {
        this.budget = budget;
        return this;
    }

    public static ProviderInfoDto from(LlmProviderAdapter a) {
        return new ProviderInfoDto(
                a.providerId(), a.displayName(), a.capabilities(), a.isAvailable(), java.util.Map.of());
    }

    public static ProviderInfoDto from(LlmProviderAdapter a, java.util.Map<String, java.time.Duration> cooling, boolean available) {
        java.util.Map<String, Long> ms = new java.util.TreeMap<>();
        cooling.forEach((k, d) -> ms.put(k, d.toMillis()));
        return new ProviderInfoDto(
                a.providerId(), a.displayName(), a.capabilities(), available, ms);
    }
}
