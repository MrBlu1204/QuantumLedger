# Idempotency keys: design (as built)

## Purpose
A client retry after a lost response must not move money twice. With an Idempotency-Key header, a repeat of the same request returns the stored original response instead of running again.

## API
Send `Idempotency-Key: <1-64 characters, for example a UUID>` on `POST /api/v1/transfers` and `POST /api/v1/accounts/{accountId}/add-money`. The header is required for logged-in users.

| Situation | HTTP | Code |
|---|---|---|
| First request with this key | normal response | |
| Same key, same request, already finished | stored status and body, header `Idempotent-Replayed: true` | |
| Same key, first request still running | 409, `Retry-After: 1` | IDEMPOTENCY_KEY_IN_PROGRESS |
| Same key, different method/path/body | 422 | IDEMPOTENCY_KEY_REUSED |
| Header missing (logged in) | 400 | MISSING_IDEMPOTENCY_KEY |
| Header blank or longer than 64 characters | 400 | INVALID_IDEMPOTENCY_KEY |
| Not logged in | 401 | (security layer) |

The key is scoped to the user, so two users can use the same key value.

## Flow
1. The filter runs after JWT authentication. Not a protected POST path: pass through. Not logged in: pass through (security answers 401).
2. Header missing or invalid: 400.
3. Read the body once and hash method + path + body (SHA-256).
4. Claim the key by inserting a row. The unique index on (user, key) picks one winner.
5. STARTED: run the request. Store status and body, then send the response. Status 400 or 503: release the key instead (nothing happened). If an exception escapes, the key stays IN_PROGRESS.
6. Otherwise answer by the existing row: different hash, MISMATCH; completed, REPLAY; running, IN_PROGRESS.

## Components (package idempotency)
IdempotencyFilter, CachedBodyRequest (re-readable body), IdempotencyService (claim, complete, release), Claim (STARTED/REPLAY/IN_PROGRESS/MISMATCH), IdempotencyKey (entity + state machine, no setters), IdempotencyStatus, IdempotencyKeyRepository, RequestFingerprint, IdempotencyProperties, IdempotencyCleanup, IdempotencyCleanupProperties, IdempotencyCleanupJob, IdempotencyConfig. SecurityConfig registers the filter.

## Data (migration V12)
idempotency_keys: idempotency_id, fk_user_id, idempotency_key (64), request_hash (64), status, response_status, response_body, expire_time, create_time, update_time. UNIQUE (fk_user_id, idempotency_key). A check ties COMPLETED to a stored response and IN_PROGRESS to none. Index idx_idempotency_expire.

## Config
app.idempotency.ttl 24h. app.idempotency.cleanup: enabled, cron (hourly at :15), batch-size 1000 (disabled in tests).

## Safety properties
- One winner per (user, key) is decided by the database, not by Java code.
- claim() refuses to run inside a transaction. Each repository call commits on its own.
- A response is stored before it is sent.
- Unknown outcome leaves the key IN_PROGRESS: wait, never pay twice.
- release() never deletes a COMPLETED key.
- Cleanup deletes in short batches and is safe to run on several servers.
- End to end: the client key protects client to server. The add-money requestRef protects server to provider.

## Tests (36 new, suite 201)
IdempotencyKeyTest 6, RequestFingerprintTest 3, IdempotencyServiceTest 9 (including 8 racing claims), IdempotencyFilterTest 1, IdempotencyHttpTest 8, IdempotencyAddMoneyHttpTest 6, IdempotencyCleanupTest 3.

## Known limitations (with fixing phase)
| Limitation | Fix |
|---|---|
| A key left IN_PROGRESS by a crash blocks retries until the TTL, then is deleted | Status-check/recovery job (later) |
| Add-money crash after the gateway call leaves the request PENDING and the key IN_PROGRESS; requestRef is not derived from the key | Status-check job |
| Only the status and body are stored, not response headers such as Retry-After | Later if needed |
| The fingerprint uses the raw body: the same JSON reformatted counts as a different request (422) | Acceptable; clients retry the same bytes |
| An unexpected 500 is stored and replayed; the client needs a new key | Deliberate (Stripe-style) |
| Protected paths are a code constant; the whole body is read into memory | Move to config / add a size limit with rate limiting |
| HTTP test helpers are duplicated across test classes | Small chore (shared HttpTestSupport) |
| No rate limiting yet | Day 10 |