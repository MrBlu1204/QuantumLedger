package com.quantumledger.app.idempotency;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.idempotency.cleanup.enabled", havingValue = "true")
public class IdempotencyCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyCleanupJob.class);

    private final IdempotencyCleanup cleanup;

    public IdempotencyCleanupJob(IdempotencyCleanup cleanup) {
        this.cleanup = cleanup;
    }

    @Scheduled(cron = "${app.idempotency.cleanup.cron}")
    public void run(){
        int removed = cleanup.purgeExpired();
        log.info("Idempotency cleanup removed {} expired key(s)", removed);
    }
}
