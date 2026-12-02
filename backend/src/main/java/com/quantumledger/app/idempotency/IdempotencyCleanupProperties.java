package com.quantumledger.app.idempotency;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.idempotency.cleanup")
public record IdempotencyCleanupProperties(int batchSize) {

    public IdempotencyCleanupProperties{
        if(batchSize <= 0){
            throw new IllegalArgumentException("app.idempotency.cleanup.batch-size must be positive");
        }
    }
}
