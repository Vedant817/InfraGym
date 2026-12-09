package com.archforge.gateway.config;

import java.security.Principal;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.Assert;

@Configuration(proxyBeanMethods = false)
public class RateLimitConfig {

    @Bean
    @org.springframework.context.annotation.Primary
    public KeyResolver userKeyResolver() {
        // Downstream services use Basic auth. Spring Security verifies the same
        // configured credentials here, so the principal (not X-User-Id or a raw
        // Authorization value) is a stable, authenticated rate-limit identity.
        return exchange -> exchange.getPrincipal().map(Principal::getName);
    }

    /**
     * The identity of a request that has no principal yet.
     *
     * Sign-in and registration are the only public routes, and they are exactly the
     * ones brute force aims at, so they still need a budget. The socket address is
     * used rather than X-Forwarded-For: that header is caller-controlled and would
     * let an attacker pick a fresh bucket per guess. Behind a trusted proxy the
     * address is the proxy's unless forwarded-header support is configured.
     */
    @Bean
    public KeyResolver clientAddressKeyResolver() {
        return exchange -> reactor.core.publisher.Mono
                .justOrEmpty(exchange.getRequest().getRemoteAddress())
                .map(address -> address.getAddress().getHostAddress());
    }

    @Bean
    @org.springframework.context.annotation.Primary
    public RedisRateLimiter redisRateLimiter(
            @Value("${gateway.rate-limit.requests-per-minute:60}") int requestsPerMinute,
            @Value("${gateway.rate-limit.burst-capacity:10}") int burstCapacity) {
        Assert.isTrue(requestsPerMinute > 0, "requests-per-minute must be positive");
        Assert.isTrue(burstCapacity > 0, "burst-capacity must be positive");
        // Redis replenishes per second. Charging 60 tokens/request expresses RPM
        // exactly, including rates below one request/second. Burst is in requests.
        int tokenCapacity = Math.multiplyExact(burstCapacity, 60);
        Assert.isTrue(tokenCapacity >= requestsPerMinute,
                "burst-capacity must hold at least one second of replenishment");
        return new RedisRateLimiter(requestsPerMinute, tokenCapacity, 60);
    }

    /**
     * The budget for the public sign-in routes.
     *
     * Separate and much larger than the per-user budget, because these requests have
     * no user yet and, behind the frontend proxy, all arrive from one address. A
     * shared bucket tight enough to stop guessing would lock out every browser; this
     * one only blunts gross abuse, and {@code LoginThrottle} is what actually caps
     * guesses per account.
     */
    @Bean
    public RedisRateLimiter authRateLimiter(
            @Value("${gateway.rate-limit.auth-requests-per-minute:300}") int requestsPerMinute,
            @Value("${gateway.rate-limit.auth-burst-capacity:60}") int burstCapacity) {
        Assert.isTrue(requestsPerMinute > 0, "auth requests-per-minute must be positive");
        Assert.isTrue(burstCapacity > 0, "auth burst-capacity must be positive");
        int tokenCapacity = Math.multiplyExact(burstCapacity, 60);
        Assert.isTrue(tokenCapacity >= requestsPerMinute,
                "auth burst-capacity must hold at least one second of replenishment");
        return new RedisRateLimiter(requestsPerMinute, tokenCapacity, 60);
    }
}
