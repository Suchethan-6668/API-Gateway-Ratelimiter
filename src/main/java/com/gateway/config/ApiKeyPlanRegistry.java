package com.gateway.config;

import lombok.Getter;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Map;
import java.util.Optional;

@Component
public class ApiKeyPlanRegistry {

    private final Map<String, PlanConfig> apiKeyPlans = Map.of(
            "free-key-123", new PlanConfig("FREE", 10, 5),
            "premium-key-999", new PlanConfig("PREMIUM", 100, 50)
    );

    public PlanConfig resolvePlan(String apiKey) {
        if (!StringUtils.hasText(apiKey)) {
            return defaultFreePlan();
        }
        return apiKeyPlans.getOrDefault(apiKey.trim(), defaultFreePlan());
    }

    public Optional<PlanConfig> resolveRegisteredPlan(String apiKey) {
        if (!StringUtils.hasText(apiKey)) {
            return Optional.empty();
        }
        return Optional.ofNullable(apiKeyPlans.get(apiKey.trim()));
    }

    public PlanConfig defaultFreePlan() {
        return new PlanConfig("FREE", 10, 5);
    }

    @Getter
    public static class PlanConfig {
        private final String tierName;
        private final int capacity;
        private final int refillTokensPerSecond;

        public PlanConfig(String tierName, int capacity, int refillTokensPerSecond) {
            this.tierName = tierName;
            this.capacity = capacity;
            this.refillTokensPerSecond = refillTokensPerSecond;
        }
    }
}
