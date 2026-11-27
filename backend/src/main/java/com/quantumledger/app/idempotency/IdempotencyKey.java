package com.quantumledger.app.idempotency;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

@Entity
@Table(name = "idempotency_keys")
public class IdempotencyKey {

    static final int MAX_KEY_LENGTH = 64;
    static final int HASH_LENGTH = 64; // SHA-256 as hex

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "idempotency_id")
    private Long idempotencyId;

    @Column(name = "fk_user_id", nullable = false, updatable = false)
    private Long userId;

    @Column(name = "idempotency_key", nullable = false, updatable = false, length = MAX_KEY_LENGTH)
    private String key;

    @Column(name = "request_hash", nullable = false, updatable = false, length = HASH_LENGTH)
    private String requestHash;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false)
    private IdempotencyStatus status;

    @Column(name = "response_status")
    private Integer responseStatus;

    @Column(name = "response_body")
    private String responseBody;

    @Column(name = "expire_time", nullable = false, updatable = false)
    private Instant expireTime;

    @Column(name = "create_time", nullable = false, updatable = false)
    private Instant createTime;

    @Column(name = "update_time", nullable = false)
    private Instant updateTime;

    protected IdempotencyKey() { }


    public static IdempotencyKey start(Long userId, String key, String requestHash, Instant expireTime) {

        if(userId == null || expireTime == null) {
            throw new IllegalArgumentException("idempotency key is missing required value(s)");
        }
        if(key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("idempotency key must be 1 to " + MAX_KEY_LENGTH + " character(s)");
        }
        if(requestHash == null || requestHash.length() != HASH_LENGTH) {
            throw new IllegalArgumentException("request hash must be" + HASH_LENGTH + " character(s)");
        }

        IdempotencyKey idempotencyKey = new IdempotencyKey();
        idempotencyKey.userId = userId;
        idempotencyKey.key = key;
        idempotencyKey.requestHash = requestHash;
        idempotencyKey.expireTime = expireTime;
        idempotencyKey.status = IdempotencyStatus.IN_PROGRESS;

        return idempotencyKey;

    }


    public void complete(int responseStatus, String responseBody){

        if(this.status != IdempotencyStatus.IN_PROGRESS) {
            throw new IllegalStateException("idempotency key is already" + status);
        }
        if(responseBody == null) {
            throw new IllegalArgumentException("a completed key needs the response body");
        }

        this.status = IdempotencyStatus.COMPLETED;
        this.responseStatus = responseStatus;
        this.responseBody = responseBody;
    }

    @PrePersist
    void onCreate() {
        this.createTime = Instant.now();
        this.updateTime = this.createTime;
    }

    @PreUpdate
    void onUpdate() {
        this.updateTime = Instant.now();
    }

    public Long getIdempotencyId() {
        return idempotencyId;
    }

    public Long getUserId() {
        return userId;
    }

    public String getKey() {
        return key;
    }

    public String getRequestHash() {
        return requestHash;
    }

    public IdempotencyStatus getStatus() {
        return status;
    }

    public Integer getResponseStatus() {
        return responseStatus;
    }

    public String getResponseBody() {
        return responseBody;
    }

    public Instant getExpireTime() {
        return expireTime;
    }

    public Instant getCreateTime() {
        return createTime;
    }

    public Instant getUpdateTime() {
        return updateTime;
    }
}
