CREATE TABLE idempotency_keys (
                                  idempotency_id      BIGINT          NOT NULL AUTO_INCREMENT,
                                  fk_user_id          BIGINT          NOT NULL,
                                  idempotency_key     VARCHAR(64)     NOT NULL,
                                  request_hash        CHAR(64)        NOT NULL,
                                  status              VARCHAR(20)     NOT NULL DEFAULT 'IN_PROGRESS',
                                  response_status     INT             NULL,
                                  response_body       TEXT            NULL,
                                  expire_time         DATETIME(6)     NOT NULL,
                                  create_time         DATETIME(6)     NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                                  update_time         DATETIME(6)     NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),

                                  PRIMARY KEY (idempotency_id),
                                  CONSTRAINT unique_idempotency_user_key  UNIQUE (fk_user_id, idempotency_key),

                                  CONSTRAINT fk_idempotency_user          FOREIGN KEY (fk_user_id) REFERENCES users (user_id),

                                  CONSTRAINT chk_idempotency_status       CHECK ( status IN ('IN_PROGRESS', 'COMPLETED') ),
                                  CONSTRAINT chk_idempotency_response     CHECK (
                                      (status = 'COMPLETED' AND response_status IS NOT NULL AND response_body IS NOT NULL)
                                          OR (status = 'IN_PROGRESS' AND response_status IS NULL AND response_body IS NULL) ),

                                  INDEX idx_idempotency_expire            (expire_time)

) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;