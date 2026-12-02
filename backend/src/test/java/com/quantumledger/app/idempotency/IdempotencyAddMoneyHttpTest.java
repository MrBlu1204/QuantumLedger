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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class IdempotencyAddMoneyHttpTest extends AbstractIntegrationTest {

    @Value("${local.server.port}")
    int port;

    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private static final AtomicLong HTTP_USERS = new AtomicLong(400000);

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

    private HttpResponse<String> addMoney(TestUser user, long amountMinor, String payerRef, String key) throws Exception {
        return post("/api/v1/accounts/%d/add-money".formatted(walletOf(user).getAccountId()),
                "{\"amountMinor\":%d,\"method\":\"UPI\",\"payerRef\":\"%s\"}".formatted(amountMinor, payerRef),
                user.token(), key);
    }

    private int countAddMoneyRows() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM add_money_requests", Integer.class);
    }

    private static String replayed(HttpResponse<String> response) {
        return response.headers().firstValue("Idempotent-Replayed").orElse("no");
    }

    // --------- tests ---------

    @Test
    void approvedAddMoneyIsReplayedAndCreditsOnce() throws Exception {
        TestUser asha = registerAndLogin("Asha");

        HttpResponse<String> first = addMoney(asha, 50_000, "asha@upi", "key-1");
        HttpResponse<String> second = addMoney(asha, 50_000, "asha@upi", "key-1");

        assertEquals(201, first.statusCode(), first.body());
        assertEquals(201, second.statusCode(), second.body());
        assertEquals(first.body(), second.body());
        assertEquals("true", replayed(second));
        assertEquals(50_000, balanceOf(walletOf(asha)));
        assertEquals(1, countAddMoneyRows());
    }

    @Test
    void declinedAddMoneyIsReplayedWithoutAskingTheGatewayAgain() throws Exception {
        TestUser asha = registerAndLogin("Asha");

        HttpResponse<String> first = addMoney(asha, 50_000, "asha@fail", "key-1");
        HttpResponse<String> second = addMoney(asha, 50_000, "asha@fail", "key-1");

        assertEquals(422, first.statusCode(), first.body());
        assertEquals("FAILED", field(first.body(), "status"));
        assertEquals(422, second.statusCode(), second.body());
        assertEquals(first.body(), second.body());
        assertEquals("true", replayed(second));
        assertEquals(1, countAddMoneyRows());
        assertEquals(0, balanceOf(walletOf(asha)));
    }

    @Test
    void unknownOutcomeIsReplayedAsPending() throws Exception {
        TestUser asha = registerAndLogin("Asha");

        HttpResponse<String> first = addMoney(asha, 50_000, "asha@timeout", "key-1");
        HttpResponse<String> second = addMoney(asha, 50_000, "asha@timeout", "key-1");

        assertEquals(202, first.statusCode(), first.body());
        assertEquals("PENDING", field(first.body(), "status"));
        assertEquals(202, second.statusCode(), second.body());
        assertEquals(first.body(), second.body());
        assertEquals(1, countAddMoneyRows());
        assertEquals(0, balanceOf(walletOf(asha)));
    }

    @Test
    void sameKeyOnADifferentEndpointIsRejected() throws Exception {
        TestUser asha = registerAndLogin("Asha");
        TestUser ravi = registerAndLogin("Ravi");
        fund(walletOf(asha), 100_000);

        HttpResponse<String> transfer = post("/api/v1/transfers",
                "{\"receiverPhone\":\"%s\",\"amountMinor\":1000}".formatted(ravi.phone()), asha.token(), "key-1");
        assertEquals(201, transfer.statusCode(), transfer.body());

        HttpResponse<String> addMoney = addMoney(asha, 1_000, "asha@upi", "key-1");

        assertEquals(422, addMoney.statusCode(), addMoney.body());
        assertEquals("IDEMPOTENCY_KEY_REUSED", field(addMoney.body(), "error"));
        assertEquals(0, countAddMoneyRows());
    }

    @Test
    void parallelAddMoneyWithTheSameKeyCreditsOnce() throws Exception {
        TestUser asha = registerAndLogin("Asha");

        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                go.await();
                return addMoney(asha, 10_000, "asha@upi", "key-par");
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
        assertEquals(10_000, balanceOf(walletOf(asha)));
        assertEquals(1, countAddMoneyRows());
    }

    @Test
    void missingKeyIsRejectedOnAddMoney() throws Exception {
        TestUser asha = registerAndLogin("Asha");

        HttpResponse<String> response = addMoney(asha, 50_000, "asha@upi", null);

        assertEquals(400, response.statusCode(), response.body());
        assertEquals("MISSING_IDEMPOTENCY_KEY", field(response.body(), "error"));
        assertEquals(0, countAddMoneyRows());
    }

}
