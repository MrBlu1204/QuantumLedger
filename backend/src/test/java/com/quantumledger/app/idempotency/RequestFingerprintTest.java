package com.quantumledger.app.idempotency;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RequestFingerprintTest {

    @Test
    void sameRequestGivesSameHash() {
        String a = RequestFingerprint.of("POST", "/api/v1/transfers", "{\"amountMinor\":500}");
        String b = RequestFingerprint.of("POST", "/api/v1/transfers", "{\"amountMinor\":500}");
        assertThat(a).isEqualTo(b).hasSize(64);
    }

    @Test
    void differentBodyGivesDifferentHash() {
        assertThat(RequestFingerprint.of("POST", "/x", "{\"a\":1}"))
                .isNotEqualTo(RequestFingerprint.of("POST", "/x", "{\"a\":2}"));
    }

    @Test
    void differentPathGivesDifferentHash() {
        assertThat(RequestFingerprint.of("POST", "/x", "{}"))
                .isNotEqualTo(RequestFingerprint.of("POST", "/y", "{}"));
    }
}
