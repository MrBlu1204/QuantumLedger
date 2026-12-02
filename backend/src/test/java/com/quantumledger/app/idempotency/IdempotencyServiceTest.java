package com.quantumledger.app.idempotency;

import com.quantumledger.app.AbstractIntegrationTest;
import com.quantumledger.app.account.Account;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IdempotencyServiceTest extends AbstractIntegrationTest {

    private static final String HASH = RequestFingerprint.of("POST", "/api/v1/transfers", "{\"amountMinor\":500}");
    private static final String OTHER = RequestFingerprint.of("POST", "/api/v1/transfers", "{\"amountMinor\":900}");

    @Autowired
    IdempotencyService service;

    @Autowired
    IdempotencyKeyRepository repository;

    @Autowired
    PlatformTransactionManager txManager;

    @Test
    void firstClaimStarts() {
        Account wallet = newWallet("Asha");

        Claim claim = service.claim(wallet.getUserId(), "key-1", HASH);

        assertThat(claim.type()).isEqualTo(Claim.Type.STARTED);
        assertThat(claim.idempotencyId()).isNotNull();
    }

    @Test
    void sameRequestWhileFirstIsRunningIsInProgress() {
        Account wallet = newWallet("Asha");
        service.claim(wallet.getUserId(), "key-1", HASH);

        assertThat(service.claim(wallet.getUserId(), "key-1", HASH).type())
                .isEqualTo(Claim.Type.IN_PROGRESS);
    }

    @Test
    void completedKeyReplaysTheStoredResponse() {
        Account wallet = newWallet("Asha");
        Claim first = service.claim(wallet.getUserId(), "key-1", HASH);
        service.complete(first.idempotencyId(), 201, "{\"ok\":true}");

        Claim again = service.claim(wallet.getUserId(), "key-1", HASH);

        assertThat(again.type()).isEqualTo(Claim.Type.REPLAY);
        assertThat(again.responseStatus()).isEqualTo(201);
        assertThat(again.responseBody()).isEqualTo("{\"ok\":true}");
    }

    @Test
    void sameKeyWithDifferentRequestIsMismatch() {
        Account wallet = newWallet("Asha");
        Claim first = service.claim(wallet.getUserId(), "key-1", HASH);
        service.complete(first.idempotencyId(), 201, "{}");

        assertThat(service.claim(wallet.getUserId(), "key-1", OTHER).type())
                .isEqualTo(Claim.Type.MISMATCH);
    }

    @Test
    void releasedKeyCanBeClaimedAgain() {
        Account wallet = newWallet("Asha");
        Claim first = service.claim(wallet.getUserId(), "key-1", HASH);

        service.release(first.idempotencyId());

        assertThat(service.claim(wallet.getUserId(), "key-1", HASH).type())
                .isEqualTo(Claim.Type.STARTED);
    }

    @Test
    void releaseNeverDeletesACompletedKey() {
        Account wallet = newWallet("Asha");
        Claim first = service.claim(wallet.getUserId(), "key-1", HASH);
        service.complete(first.idempotencyId(), 201, "{}");

        service.release(first.idempotencyId());

        assertThat(service.claim(wallet.getUserId(), "key-1", HASH).type())
                .isEqualTo(Claim.Type.REPLAY);
    }

    @Test
    void expiredKeyIsReplacedByANewClaim() {
        Account wallet = newWallet("Asha");
        // 3 days in the past: far enough that no time zone difference can matter
        jdbc.update("INSERT INTO idempotency_keys (fk_user_id, idempotency_key, request_hash, status, "
                        + "response_status, response_body, expire_time) "
                        + "VALUES (?, 'key-1', ?, 'COMPLETED', 201, '{}', DATE_SUB(NOW(6), INTERVAL 3 DAY))",
                wallet.getUserId(), OTHER);

        assertThat(service.claim(wallet.getUserId(), "key-1", HASH).type())
                .isEqualTo(Claim.Type.STARTED);
    }

    @Test
    void onlyOneOfManyConcurrentClaimsStarts() throws Exception {
        Account wallet = newWallet("Asha");
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);

        List<Future<Claim>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return service.claim(wallet.getUserId(), "key-1", HASH);
            }));
        }
        ready.await();
        go.countDown();

        List<Claim> claims = new ArrayList<>();
        for (Future<Claim> f : futures) {
            claims.add(f.get(30, TimeUnit.SECONDS));
        }
        pool.shutdown();

        assertThat(claims).filteredOn(c -> c.type() == Claim.Type.STARTED).hasSize(1);
        assertThat(claims).filteredOn(c -> c.type() == Claim.Type.IN_PROGRESS).hasSize(threads - 1);
        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    void claimRefusesToRunInsideATransaction() {
        Account wallet = newWallet("Asha");

        assertThatThrownBy(() -> new TransactionTemplate(txManager).executeWithoutResult(
                status -> service.claim(wallet.getUserId(), "key-1", HASH)))
                .isInstanceOf(IllegalStateException.class);
    }
}
