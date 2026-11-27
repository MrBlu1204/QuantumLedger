package com.quantumledger.app.idempotency;

import com.quantumledger.app.AbstractIntegrationTest;
import com.quantumledger.app.account.Account;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IdempotencyKeyTest extends AbstractIntegrationTest {

    private static final String HASH = "a".repeat(64);

    @Autowired
    IdempotencyKeyRepository repository;

    private IdempotencyKey start(Long userId, String key) {
        return IdempotencyKey.start(userId, key, HASH, Instant.now().plus(24, ChronoUnit.HOURS));
    }

    @Test
    void startedKeyIsSavedInProgressWithoutResponse() {
        Account wallet = newWallet("Asha");
        repository.save(start(wallet.getUserId(), "key-1"));

        IdempotencyKey found = repository.findByUserIdAndKey(wallet.getUserId(), "key-1").orElseThrow();
        assertThat(found.getStatus()).isEqualTo(IdempotencyStatus.IN_PROGRESS);
        assertThat(found.getRequestHash()).isEqualTo(HASH);
        assertThat(found.getResponseStatus()).isNull();
        assertThat(found.getResponseBody()).isNull();
    }

    @Test
    void completeStoresTheResponseForReplay() {
        Account wallet = newWallet("Asha");
        IdempotencyKey saved = repository.save(start(wallet.getUserId(), "key-1"));

        saved.complete(201, "{\"ok\":true}");
        repository.save(saved);

        IdempotencyKey found = repository.findById(saved.getIdempotencyId()).orElseThrow();
        assertThat(found.getStatus()).isEqualTo(IdempotencyStatus.COMPLETED);
        assertThat(found.getResponseStatus()).isEqualTo(201);
        assertThat(found.getResponseBody()).isEqualTo("{\"ok\":true}");
    }

    @Test
    void completingTwiceIsRejected() {
        IdempotencyKey key = start(1L, "key-1");
        key.complete(201, "{}");

        assertThatThrownBy(() -> key.complete(201, "{}"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sameUserCannotStartTheSameKeyTwice() {
        Account wallet = newWallet("Asha");
        repository.saveAndFlush(start(wallet.getUserId(), "key-1"));

        assertThatThrownBy(() -> repository.saveAndFlush(start(wallet.getUserId(), "key-1")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void differentUsersMayUseTheSameKey() {
        Account asha = newWallet("Asha");
        Account ravi = newWallet("Ravi");

        repository.saveAndFlush(start(asha.getUserId(), "key-1"));
        repository.saveAndFlush(start(ravi.getUserId(), "key-1"));

        assertThat(repository.count()).isEqualTo(2);
    }

    @Test
    void databaseRejectsCompletedRowWithoutResponse() {
        Account wallet = newWallet("Asha");

        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO idempotency_keys (fk_user_id, idempotency_key, request_hash, status, expire_time) "
                        + "VALUES (?, 'raw-key', ?, 'COMPLETED', NOW(6))", wallet.getUserId(), HASH))
                .isInstanceOf(DataAccessException.class);
    }

}
