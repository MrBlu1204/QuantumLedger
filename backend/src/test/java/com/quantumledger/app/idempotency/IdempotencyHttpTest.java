package com.quantumledger.app.idempotency;

import com.quantumledger.app.AbstractIntegrationTest;
import com.quantumledger.app.account.Account;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class IdempotencyHttpTest extends AbstractIntegrationTest {

    @Value("${local.server.port}")
    int port;

    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private static final AtomicLong HTTP_USERS = new AtomicLong(300000);

    private record TestUser(long userId, String phone, String token) { }

    // --------- helper methods ---------

    private HttpResponse<String> post(String path, String json, String bearer, String idempotencyKey) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*\"?([^\",}]+)").matcher(json);
        assertTrue(m.find(), "field '" + name + "' not found in: " + json);
        return m.group(1);
    }

    private TestUser registerAndLogin(String firstName) throws Exception {
        long n = HTTP_USERS.getAndIncrement();
        String email = firstName.toLowerCase() + n + "@example.com";
        String phone = String.format("8%09d", n);

        HttpResponse<String> signup = post("/api/v1/auth/signup", """
                {"firstName":"%s","lastName":"Test","email":"%s","phone":"%s","password":"StrongPass123"}
                """.formatted(firstName, email, phone), null, null);
        assertEquals(201, signup.statusCode(), signup.body());

        HttpResponse<String> login = post("/api/v1/auth/login", """
                {"email":"%s","password":"StrongPass123"}
                """.formatted(email), null, null);
        assertEquals(200, login.statusCode(), login.body());

        return new TestUser(Long.parseLong(field(signup.body(), "userId")), phone,
                field(login.body(), "accessToken"));
    }

    private Account walletOf(TestUser user) {
        return accountRepository.findByUserIdAndCurrency(user.userId(), "INR").orElseThrow();
    }

    private HttpResponse<String> transfer(TestUser from, TestUser to, long amountMinor, String key) throws Exception {
        return post("/api/v1/transfers",
                "{\"receiverPhone\":\"%s\",\"amountMinor\":%d}".formatted(to.phone(), amountMinor),
                from.token(), key);
    }

    private int countTransfers() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM transfers", Integer.class);
    }

    private static String replayed(HttpResponse<String> response) {
        return response.headers().firstValue("Idempotent-Replayed").orElse("no");
    }

    // --------- tests ---------

    @Test
    void patternWithoutLeadingSlashIsRejectedAtStartup() {
        assertThatThrownBy(() -> new IdempotencyFilter(null, List.of("api/v1/transfers")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sameKeyReplaysTheFirstResponseAndMovesMoneyOnce() throws Exception {
        TestUser asha = registerAndLogin("Asha");
        TestUser ravi = registerAndLogin("Ravi");
        fund(walletOf(asha), 100_000);

        HttpResponse<String> first = transfer(asha, ravi, 25_000, "key-1");
        HttpResponse<String> second = transfer(asha, ravi, 25_000, "key-1");

        assertEquals(201, first.statusCode(), first.body());
        assertEquals(201, second.statusCode(), second.body());
        assertEquals(first.body(), second.body());
        assertEquals("no", replayed(first));
        assertEquals("true", replayed(second));
        assertEquals(75_000, balanceOf(walletOf(asha)));
        assertEquals(25_000, balanceOf(walletOf(ravi)));
        assertEquals(1, countTransfers());
    }

    @Test
    void sameKeyWithDifferentBodyIsRejected() throws Exception {
        TestUser asha = registerAndLogin("Asha");
        TestUser ravi = registerAndLogin("Ravi");
        fund(walletOf(asha), 100_000);

        transfer(asha, ravi, 25_000, "key-1");
        HttpResponse<String> second = transfer(asha, ravi, 30_000, "key-1");

        assertEquals(422, second.statusCode(), second.body());
        assertEquals("IDEMPOTENCY_KEY_REUSED", field(second.body(), "error"));
        assertEquals(75_000, balanceOf(walletOf(asha)));
        assertEquals(1, countTransfers());
    }

    @Test
    void rejectedTransferIsReplayedAndNeedsANewKeyToTryAgain() throws Exception {
        TestUser asha = registerAndLogin("Asha");
        TestUser ravi = registerAndLogin("Ravi");
        fund(walletOf(asha), 1_000);

        HttpResponse<String> first = transfer(asha, ravi, 5_000, "key-1");
        assertEquals(422, first.statusCode(), first.body());
        assertEquals("INSUFFICIENT_FUNDS", field(first.body(), "error"));

        fund(walletOf(asha), 100_000);

        HttpResponse<String> sameKey = transfer(asha, ravi, 5_000, "key-1");
        assertEquals(422, sameKey.statusCode(), sameKey.body());
        assertEquals("true", replayed(sameKey));

        HttpResponse<String> newKey = transfer(asha, ravi, 5_000, "key-2");
        assertEquals(201, newKey.statusCode(), newKey.body());
    }

    @Test
    void validationFailureReleasesTheKey() throws Exception {
        TestUser asha = registerAndLogin("Asha");
        TestUser ravi = registerAndLogin("Ravi");
        fund(walletOf(asha), 100_000);

        HttpResponse<String> bad = post("/api/v1/transfers", "{\"amountMinor\":5000}", asha.token(), "key-1");
        assertEquals(400, bad.statusCode(), bad.body());

        HttpResponse<String> good = transfer(asha, ravi, 5_000, "key-1");
        assertEquals(201, good.statusCode(), good.body());
        assertEquals("no", replayed(good));
    }

    @Test
    void parallelRequestsWithTheSameKeyMoveMoneyOnce() throws Exception {
        TestUser asha = registerAndLogin("Asha");
        TestUser ravi = registerAndLogin("Ravi");
        fund(walletOf(asha), 100_000);

        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                go.await();
                return transfer(asha, ravi, 10_000, "key-par");
            }));
        }
        go.countDown();

        List<Integer> statuses = new ArrayList<>();
        for (Future<HttpResponse<String>> f : futures) {
            statuses.add(f.get(60, TimeUnit.SECONDS).statusCode());
        }
        pool.shutdown();

        assertTrue(statuses.stream().allMatch(s -> s == 201 || s == 409), statuses.toString());
        assertTrue(statuses.contains(201), statuses.toString());
        assertEquals(90_000, balanceOf(walletOf(asha)));
        assertEquals(1, countTransfers());
    }

    @Test
    void tooLongKeyIsRejected() throws Exception {
        TestUser asha = registerAndLogin("Asha");
        TestUser ravi = registerAndLogin("Ravi");
        fund(walletOf(asha), 100_000);

        HttpResponse<String> response = transfer(asha, ravi, 5_000, "k".repeat(65));

        assertEquals(400, response.statusCode(), response.body());
        assertEquals("INVALID_IDEMPOTENCY_KEY", field(response.body(), "error"));
        assertEquals(0, countTransfers());
    }

    @Test
    void missingKeyIsRejectedOnTransfers() throws Exception {
        TestUser asha = registerAndLogin("Asha");
        TestUser ravi = registerAndLogin("Ravi");
        fund(walletOf(asha), 100_000);

        HttpResponse<String> response = transfer(asha, ravi, 5_000, null);

        assertEquals(400, response.statusCode(), response.body());
        assertEquals("MISSING_IDEMPOTENCY_KEY", field(response.body(), "error"));
        assertEquals(0, countTransfers());
        assertEquals(100_000, balanceOf(walletOf(asha)));
    }

    @Test
    void missingTokenStillGives401NotMissingKey() throws Exception {
        HttpResponse<String> response = post("/api/v1/transfers",
                "{\"receiverPhone\":\"8000000000\",\"amountMinor\":5000}", null, null);

        assertEquals(401, response.statusCode());
    }

}
