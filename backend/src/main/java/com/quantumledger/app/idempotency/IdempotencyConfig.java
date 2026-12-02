package com.quantumledger.app.idempotency;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({IdempotencyProperties.class, IdempotencyCleanupProperties.class})
class IdempotencyConfig {

}
