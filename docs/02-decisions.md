# Decision log

## 001 – Database: MySQL 8.4 (InnoDB)
- Date: 2026-10-09
- Context: Needs ACID transactions, row locking, and AWS RDS support.
- Options: PostgreSQL, MySQL.
- Decision: MySQL, because I already know it and can focus on
  ledger, idempotency and transaction concepts.
- Trade-offs: No partial indexes and non-transactional DDL, so
  migrations need care. Default isolation is Repeatable Read.

## 002 – Schema changes via Flyway migrations
- Date: 2026-10-09
- Decision: All schema changes are versioned SQL files. Applied migrations are never edited.
  Hibernate ddl-auto is "validate" only.

## 003 – Deploy a small MVP version at the end of phase 5
- Date: 2026-10-09
- Decision: Deploy to AWS right after the MVP to find deployment problems early.

## 004 – Sensitive data isolation
- Date: 2026-10-10
- Decision: Separate schemas and per-module DB users now; secrets in a vault, not a database;
  field-level encryption for KYC data later. Truly separate database only for KYC documents.
- Reason: A second database for passwords would break atomic signup and add little protection
  if the app can read both. Least privilege and a vault give most of the benefit.

## 005 – User lifecycle: status vs is_deleted
- Date: 2026-10-10
- status = lifecycle: ACTIVE, CLOSED (user can self-recover), BLOCKED (support only).
- is_deleted = soft delete for audit; only the bank can restore, with the user's consent.
- Users are never hard-deleted. Email and phone stay reserved after deletion.
- full_name = first +  last, built in exactly one place (the User entity).

## 006 – Credentials in a separate table
- Date: 2026-10-11
- Decision: Password hashes live in user_credentials (one row per user), created by migration V3.
  Signup writes users and user_credentials in one transaction.
- Plan: move user_credentials to its own schema with a separate DB user in phase 5.5.
  Secrets go in a vault, not a database.

## 007 – Authentication and sessions
- Access token: JWT, HS256, 15 minutes, built with Spring Security's Nimbus support.
  Claims: iss, sub (user id), iat, exp, jti. No personal data in the token.
- Refresh token: opaque 256-bit random value, 7 days. Only its SHA-256 hash is stored.
  Rotated on every use. Each login starts a token family; replaying a used token revokes
  the whole family.
- The signing secret comes from the JWT_SECRET environment variable and has no default.
- Endpoints that matter re-check the user's status in the database, because a signed
  token can't be cancelled before it expires.
- Public paths are listed explicitly; everything else requires a token (deny by default).
- Known limitations, deliberately deferred: no instant access-token revocation (Redis
  deny-list on jti, phase 5), no failed-login limiting (Redis rate limiter, phase 5),
  symmetric signing key (move to asymmetric keys and a vault, phase 5.5), no grace window
  for refresh retries (phase 4).

## 008 – Money as integer minor units
- All amounts are BIGINT paise. APIs return paise (balanceMinor); clients format.
- Reason: floating point can't represent most decimals, and ledger checks need exact equality.

## 009 – Immutable double-entry ledger
- Tables: ledger_transactions, ledger_entries. Entries are positive amounts plus a direction.
- Accounts table holds user wallets and platform accounts (BANK_SETTLEMENT, FEE_INCOME),
  seeded by migration V5. A CHECK ties account type to ownership.
- A user's external bank is transaction metadata, not a ledger account.
- Balance is derived from entries; a cached balance arrives with the posting engine.
- Reversals are new transactions that reference the original (at most one, by UNIQUE constraint).

## 010 – Wallet creation via a synchronous application event
- UserService publishes UserRegisteredEvent; the account module listens and creates the wallet
  inside the signup transaction.
- Reason: one-way dependency (account depends on user), easy to extend, and no wallet-less users.
- Cost: the flow is less visible when reading UserService. Post-commit reactions (emails)
  will use a different listener type later.

## 011 – One posting engine, in its own package
- PostingService (package posting) is the only writer of ledger entries. posting depends on
  account and ledger; they do not depend on it, so there are no circular dependencies.

## 012 – Cached balance, pessimistic locks
- accounts.balance_minor is a cache with CHECK >= 0, updated in the same transaction as the entries.
- Pessimistic locking (SELECT ... FOR UPDATE), not optimistic: wallets are the most
  correctness-critical rows and contention on them is expected.
- Drift is detected by a reconciliation job; it is never auto-repaired.

## 013 – Tests run against a real MySQL
- Testcontainers (mysql:8.4), one container per test run, tests are not @Transactional.
- Concurrency tests use a start gate and exact expected outcomes. Experiments that break the
  lock and the lock order were run to confirm the tests can fail.

## 014 – A transfer is a business record plus a ledger posting, in one transaction
- transfers table (who paid whom, status) is separate from the immutable ledger.
- One UNIQUE link per ledger transaction. If either part fails, neither is saved.

## 015 – Retries only for failures that guarantee a rollback
- TransferFacade retries deadlocks and lock timeouts (allow-list), outside the transaction,
  with exponential backoff and full jitter. Business rejections and unknown outcomes are never retried.
- The facade refuses to run inside a transaction.

## 016 – HTTP error semantics
- 400 malformed, 422 business rule, 404 receiver unknown, 403 inactive sender, 503 busy (+ Retry-After).
- Error bodies carry a stable machine-readable code.

## 017 – Column naming conventions
- fk_<role>_id references users (fk_sender_id); fk_<role>_account_id references accounts;
  fk_transaction_id (transfers) references ledger_transactions.
- Migrations V1 to V8 are never edited; older ledger tables keep fk_ledger_transaction_id.

## 018 – Never load a row into the persistence context before locking it
- A pessimistic lock query returns the already-loaded (possibly stale) entity instead of refreshing it.
- TransferService therefore resolves wallets to ids only; PostingService is the only code that loads
  and locks Account entities.
- Regression tests: TransferConcurrencyTest (service level) and the parallel tests in TransferHttpTest.

## 019 — (superseded by 020) Statements use keyset pagination on transfer_id
- Decision: GET /api/v1/transfers returns newest-first pages using a cursor (last transfer_id, Base64), not page numbers.
- Why: OFFSET gets slower with depth and shifts when new rows arrive; a cursor stays fast and stable. No COUNT(*) needed: fetch limit+1 rows to compute hasMore.
- Query: two index-ordered queries (sender side, receiver side) combined with UNION ALL, top limit+1. Safe from duplicates because of chk_transfers_not_to_self. Uses existing idx_transfers_sender/receiver (fk_*_id, transfer_id); no V9 migration needed.
- Contract: limit 1–200 (default 20), invalid -> 400; bad cursor -> 400 INVALID_CURSOR; only the caller's own transfers; counterparty exposed as first name only.
- Trade-off: no total count and no jumping to page N. Acceptable for a statement feed.

## 020 — Statements are built from ledger entries with a stored running balance
- Endpoint: GET /api/v1/accounts/{accountId}/statement?limit=20&cursor=... (one statement per wallet, so a user can own several).
- A statement line = one ledger entry on that wallet. ledger_entries.balance_after_minor is written by PostingService under the account lock, backfilled by V9, and verified by the reconciliation job.
- Keyset pagination on ledger_entry_id: cursor is the last entry shown, Base64, opaque. limit 1-200 (default 20); fetch limit+1 rows to compute hasMore, no COUNT(*).
- Errors: 400 VALIDATION_FAILED / INVALID_CURSOR; 404 ACCOUNT_NOT_FOUND for another user's wallet and for an unknown wallet alike (ids cannot be probed).
- Direction is IN/OUT (API vocabulary), separate from the ledger's DEBIT/CREDIT. Counterparty first name appears on transfer lines only.
- Why not the transfers table: add-money, fees and refunds are not transfers; a per-line balance needs the ledger.
- Trade-off: one more column to keep correct; no total count and no jump-to-page-N.

## 021 — CI on GitHub Actions gates every merge to main
- Workflow .github/workflows/ci.yml: on pull_request into main and push to main; Java 17 Temurin; `./mvnw -B verify` in backend/ (116 tests).
- No DB service or secrets in CI: tests start their own MySQL via Testcontainers (Docker is preinstalled on ubuntu-latest) and set a throwaway JWT key themselves.
- PR runs test the merge of the branch with current main; push-on-main verifies the squash commit. Stale runs on a branch are cancelled; main runs are never cancelled.
- Least privilege: contents: read. Maven cache via setup-java; surefire reports uploaded only on failure.
- main ruleset: PR required, check `build-and-test` must pass and be up to date, no force-push, squash-merge only. Gate proven with a deliberate failing test.
- Trade-off: ~1m20s per run; CI minutes are a free-tier resource.

## 022 — Add-money is a three-phase flow. 
- A PENDING add_money_requests row is committed first.
- The gateway is then called outside any transaction
- The outcome is settled in a second short transaction that locks the request row (SELECT ... FOR UPDATE) and re-checks PENDING. 
- An unknown gateway outcome leaves the request PENDING, never FAILED. 
- Settling an already-settled request is a no-op.


## 023 — Payment Gateways
-Payment gateways are a Strategy (PaymentGateway), keyed by PaymentMethod and chosen by PaymentGatewayFactory. 
- Spring injects every gateway bean, and two gateways for one method make the app refuse to start. 
- New providers are new classes, with no change to the service or the factory. 
- Choosing between providers for the same method is deferred.

## 024 — Only the database-only settle steps are retried
- On lock conflicts and outside their transactions, through the shared LockConflictRetry in the common package. 
- The gateway call is never retried, because it has a real-world side effect. 
- When retries run out, the request stays PENDING and the client gets a 202. 
- TransferFacade now uses the same class.

## 025 — Idempotency keys: MySQL is the source of truth
- Clients send an Idempotency-Key header. A request is identified by (user, key) and fingerprinted by SHA-256 of method + path + body.
- Table idempotency_keys (V12) with UNIQUE (fk_user_id, idempotency_key). Status is IN_PROGRESS or COMPLETED, and a check constraint ties COMPLETED to a stored response.
- A key is claimed by inserting first and catching the duplicate-key error, never by read-then-insert: the database picks the single winner.
- Outcomes: STARTED, REPLAY (same request, already completed), IN_PROGRESS (409), MISMATCH (different request, 422).
- Redis is not used here: correctness never depends on a cache. Redis comes in for rate limiting (Day 10).
- Keys expire after app.idempotency.ttl (24h). An expired key is replaced on the next claim, and an hourly batched job removes the rest.

## 026 — Idempotency is applied by a servlet filter after JWT authentication
- IdempotencyFilter is not a bean: SecurityConfig adds it right after BearerTokenAuthenticationFilter. It guards POST on a list of paths (/api/v1/transfers and /api/v1/accounts/*/add-money). A new endpoint means a new path and no controller change. Patterns must start with "/" (checked at startup).
- The header is required on those paths for logged-in users (400 MISSING_IDEMPOTENCY_KEY). Anonymous callers still get 401.
- The response (status + body) is stored for every outcome except 400 and 503, which release the key because nothing happened. Declined and rejected results, and unexpected 500s, are replayed. A new attempt needs a new key.
- If an exception escapes the filter chain, the outcome is unknown: the key stays IN_PROGRESS (retries get 409) rather than risk a second payment.
- The response is stored before it is sent, so the client never sees an answer the server cannot replay.
- Rejected alternatives: logic in each controller (repeated code), HandlerInterceptor (cannot replace the response), AOP aspect (runs before GlobalExceptionHandler, so mapped errors are missed).


### Known limitations (deliberate, with the phase that fixes each)
- GET /api/v1/accounts/me assumes one wallet; becomes a list endpoint when a second wallet is added.
- Reconciliation's running-balance check scans every entry; needs an id or time window at scale (phase 14).
- Statement reads are not blocked for BLOCKED users (read-only access; revisit in the KYC phase).
- Actions are pinned by version tag, not commit SHA (supply-chain hardening later, with Dependabot for action and dependency updates).
- No code coverage or static analysis in CI yet.
- Docker Hub pulls of mysql:8.4 could hit rate limits on busy shared runners.
- CI builds and tests only; it does not deploy. -> Phase 13.
- A key left IN_PROGRESS by a crash blocks retries until its TTL (24h) and is then deleted, so a very late retry could run again. Needs the status-check/recovery job.
- Idempotency covers only the path list in SecurityConfig; the filter reads the whole body in memory (money bodies are tiny).