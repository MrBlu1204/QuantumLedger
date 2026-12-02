package com.quantumledger.app.idempotency;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

public interface IdempotencyKeyRepository extends JpaRepository<IdempotencyKey, Long> {

    Optional<IdempotencyKey> findByUserIdAndKey(Long userId, String key);

    /** Deletes up to {@code batch} expired rows in one short transaction; returns how many went. */
    @Modifying
    @Transactional
    @Query(value = "DELETE FROM idempotency_keys WHERE expire_time < :now LIMIT :batch", nativeQuery = true)
    int deleteExpiredBatch(@Param("now") Instant now, @Param("batch") int batch);

}
