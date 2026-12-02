package com.quantumledger.app.idempotency;

import com.quantumledger.app.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

class IdempotencyCleanupTest extends AbstractIntegrationTest {

    private static final String HASH = "a".repeat(64);

    @Autowired
    IdempotencyKeyRepository repository;

    @Autowired
    IdempotencyService service;

    @Autowired
    IdempotencyCleanup cleanup;

    /** Expired 3 days ago: far enough that no time zone difference can matter. */
    private void insertExpired(long userId, String key) {
        jdbc.update("INSERT INTO idempotency_keys (fk_user_id, idempotency_key, request_hash, status, "
                        + "response_status, response_body, expire_time) "
                        + "VALUES (?, ?, ?, 'COMPLETED', 201, '{}', DATE_SUB(NOW(6), INTERVAL 3 DAY))",
                userId, key, HASH);
    }

    @Test
    void removesOnlyExpiredKeys() {
        long userId = newWallet("Asha").getUserId();
        insertExpired(userId, "old-1");
        insertExpired(userId, "old-2");
        service.claim(userId, "fresh", HASH);

        int removed = cleanup.purgeExpired();

        assertThat(removed).isEqualTo(2);
        assertThat(repository.findByUserIdAndKey(userId, "fresh")).isPresent();
        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    void keepsDeletingUntilEveryExpiredKeyIsGoneEvenWithSmallBatches() {
        long userId = newWallet("Asha").getUserId();
        for (int i = 1; i <= 5; i++) {
            insertExpired(userId, "old-" + i);
        }
        IdempotencyCleanup smallBatches = new IdempotencyCleanup(repository, new IdempotencyCleanupProperties(2));

        int removed = smallBatches.purgeExpired();

        assertThat(removed).isEqualTo(5);
        assertThat(repository.count()).isZero();
    }

    @Test
    void doesNothingWhenThereIsNothingToRemove() {
        assertThat(cleanup.purgeExpired()).isZero();
    }

}
