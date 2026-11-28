package com.quantumledger.app.idempotency;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.Optional;

@Service
public class IdempotencyService {

    private static final int MAX_ATTEMPTS = 3;

    private final IdempotencyKeyRepository repository;
    private final IdempotencyProperties properties;

    public IdempotencyService(IdempotencyKeyRepository repository, IdempotencyProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    /**
     * Try to claim (userId, key). Not transactional on purpose: a duplicate-key insert would
     * poison a surrounding transaction, so each repository call runs in its own short one.
     */
    public Claim claim(Long userId, String key, String requestHash){
        if(TransactionSynchronizationManager.isActualTransactionActive()){
            throw new IllegalStateException("IdempotencyService.claim must not run inside a transaction");
        }

        DataIntegrityViolationException lastError = null;

        for(int attempt = 0; attempt < MAX_ATTEMPTS; attempt++){
            try{
                IdempotencyKey saved = repository.saveAndFlush(IdempotencyKey.start(
                        userId, key, requestHash, Instant.now().plus(properties.ttl())
                ));

                return Claim.started(saved.getIdempotencyId());
            } catch(DataIntegrityViolationException e){
                lastError = e; // most likely: someone already holds this key
            }

            Optional<IdempotencyKey> existing = repository.findByUserIdAndKey(userId, key);

            if(existing.isEmpty()){
                continue;  // released in the meantime, try again
            }

            if(existing.get().getExpireTime().isBefore(Instant.now())){
                repository.delete(existing.get());  // old key: remove it and try again
                continue;
            }

            return classify(existing.get(), requestHash);
        }
        throw new IllegalStateException("could not claim idempotency key", lastError);
    }


    @Transactional
    public void complete(Long idempotencyId, int responseStatus, String responseBody){
        IdempotencyKey key = repository.findById(idempotencyId)
                .orElseThrow(() -> new IllegalStateException("idempotency key " + idempotencyId + " not found"));

        key.complete(responseStatus, responseBody);
    }

    /** Give the key back so the client can retry with it. Never deletes a COMPLETED key. */
    @Transactional
    public void release(Long idempotencyId){
        repository.findById(idempotencyId)
                .filter(id -> id.getStatus() == IdempotencyStatus.IN_PROGRESS)
                .ifPresent(repository::delete);
    }

    private Claim classify(IdempotencyKey existing, String requestHash){

        if(!existing.getRequestHash().equals(requestHash)){
            return Claim.mismatch();
        }

        if(existing.getStatus() == IdempotencyStatus.COMPLETED){
            return Claim.replay(existing.getResponseStatus(), existing.getResponseBody());
        }

        return Claim.inProgress();
    }


}
