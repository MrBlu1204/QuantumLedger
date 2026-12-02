package com.quantumledger.app.idempotency;

import org.springframework.stereotype.Service;

import java.time.Instant;

@Service
public class IdempotencyCleanup {

    private final IdempotencyKeyRepository repository;
    private final IdempotencyCleanupProperties properties;

    public IdempotencyCleanup(IdempotencyKeyRepository repository, IdempotencyCleanupProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    /** Not transactional: every batch commits on its own, so locks stay short. */
    public int purgeExpired() {
        int total = 0;
        int deleted;
        do{
            deleted = repository.deleteExpiredBatch(Instant.now(), properties.batchSize());
            total += deleted;
        } while (deleted == properties.batchSize());
        return total;
    }
}
