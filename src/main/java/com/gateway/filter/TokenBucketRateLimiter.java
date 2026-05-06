package com.gateway.filter;

import com.gateway.config.ApiKeyPlanRegistry;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

@Slf4j
@Component
public class TokenBucketRateLimiter extends AbstractGatewayFilterFactory<TokenBucketRateLimiter.Config> {

    private static final String BUCKET_KEY_PREFIX = "rate_limit:bucket:";
    private static final String HEADER_X_FORWARDED_FOR = "X-Forwarded-For";
    private static final String HEADER_X_API_KEY = "X-API-Key";

    private final ReactiveStringRedisTemplate redisTemplate;
    private final RedisScript<List<?>> tokenBucketRedisScript;
    private final ApiKeyPlanRegistry apiKeyPlanRegistry;

    public TokenBucketRateLimiter(
            ReactiveStringRedisTemplate redisTemplate,
            RedisScript<List<?>> tokenBucketRedisScript,
            ApiKeyPlanRegistry apiKeyPlanRegistry
    ) {
        super(Config.class);
        this.redisTemplate = redisTemplate;
        this.tokenBucketRedisScript = tokenBucketRedisScript;
        this.apiKeyPlanRegistry = apiKeyPlanRegistry;
    }

    @Override
    public List<String> shortcutFieldOrder() {
        return List.of("requestedTokens");
    }

    @Override
    public GatewayFilter apply(Config config) {
        validate(config);

        return (exchange, chain) -> {
            String suppliedApiKey = exchange.getRequest().getHeaders().getFirst(HEADER_X_API_KEY);
            ApiKeyPlanRegistry.PlanConfig planConfig = apiKeyPlanRegistry.resolvePlan(suppliedApiKey);
            String consumerKey = resolveConsumerKey(exchange.getRequest(), suppliedApiKey);
            String bucketKey = BUCKET_KEY_PREFIX + planConfig.getTierName().toLowerCase(Locale.ROOT) + ":" + consumerKey;
            long nowMillis = System.currentTimeMillis();
            long ttlSeconds = Math.max(60, (planConfig.getCapacity() / planConfig.getRefillTokensPerSecond()) * 2L);

            return redisTemplate.execute(
                            tokenBucketRedisScript,
                            List.of(bucketKey),
                            List.of(
                                    String.valueOf(planConfig.getRefillTokensPerSecond()),
                                    String.valueOf(planConfig.getCapacity()),
                                    String.valueOf(config.getRequestedTokens()),
                                    String.valueOf(nowMillis),
                                    String.valueOf(ttlSeconds)
                            )
                    )
                    .next()
                    .flatMap(result -> handleScriptResult(exchange, chain, result, planConfig))
                    .onErrorResume(ex -> {
                        // Fail-open keeps downstream systems available when Redis is unhealthy.
                        log.error("Rate limiter Redis execution failed, allowing request", ex);
                        return chain.filter(exchange);
                    });
        };
    }

    private Mono<Void> handleScriptResult(
            ServerWebExchange exchange,
            org.springframework.cloud.gateway.filter.GatewayFilterChain chain,
            List<?> result,
            ApiKeyPlanRegistry.PlanConfig planConfig
    ) {
        if (result == null || result.size() < 2) {
            log.warn("Unexpected Redis script response: {}", result);
            return chain.filter(exchange);
        }

        int allowed = toInt(result.get(0));
        int remaining = Math.max(0, toInt(result.get(1)));
        exchange.getResponse().getHeaders().add("X-RateLimit-Remaining", String.valueOf(remaining));
        exchange.getResponse().getHeaders().add("X-RateLimit-Tier", planConfig.getTierName());

        if (allowed == 1) {
            return chain.filter(exchange);
        }

        exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        exchange.getResponse().getHeaders().add("Retry-After", String.valueOf(Duration.ofSeconds(1).toSeconds()));
        return exchange.getResponse().setComplete();
    }

    private int toInt(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        return Integer.parseInt(String.valueOf(value));
    }

    private void validate(Config config) {
        Objects.requireNonNull(config, "Rate limiter config is required");
        if (config.getRequestedTokens() <= 0) {
            throw new IllegalArgumentException("requestedTokens must be > 0");
        }
    }

    private String resolveConsumerKey(ServerHttpRequest request, String suppliedApiKey) {
        Optional<ApiKeyPlanRegistry.PlanConfig> registeredPlan = apiKeyPlanRegistry.resolveRegisteredPlan(suppliedApiKey);
        if (registeredPlan.isPresent()) {
            return suppliedApiKey.trim().toLowerCase(Locale.ROOT);
        }
        // Unregistered or missing API key is treated as free-tier anonymous traffic.
        return "anonymous:" + resolveClientIp(request);
    }

    private String resolveClientIp(ServerHttpRequest request) {
        String forwardedFor = request.getHeaders().getFirst(HEADER_X_FORWARDED_FOR);
        if (StringUtils.hasText(forwardedFor)) {
            String firstIp = forwardedFor.split(",")[0].trim().toLowerCase(Locale.ROOT);
            if (StringUtils.hasText(firstIp)) {
                return firstIp;
            }
        }

        if (request.getRemoteAddress() != null && request.getRemoteAddress().getAddress() != null) {
            return request.getRemoteAddress().getAddress().getHostAddress();
        }

        return "unknown-client";
    }

    @Data
    public static class Config {
        private int requestedTokens = 1;
    }
}
