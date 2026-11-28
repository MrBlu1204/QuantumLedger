package com.quantumledger.app.idempotency;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "app.idempotency")
public record IdempotencyProperties(Duration ttl) {

    public IdempotencyProperties{
        if(ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("app.idempotnecy.ttl must be positive");
        }
    }
}
