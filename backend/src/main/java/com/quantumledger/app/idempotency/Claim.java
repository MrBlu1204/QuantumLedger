package com.quantumledger.app.idempotency;


public record Claim(Type type, Long idempotencyId, Integer responseStatus, String responseBody) {

    public enum Type{
        STARTED,
        REPLAY,
        IN_PROGRESS,
        MISMATCH
    }

    static Claim started(Long idempotencyId){
        return new Claim(Type.STARTED, idempotencyId, null, null);
    }

    static Claim replay(int responseStatus, String responseBody){
        return new Claim(Type.REPLAY, null, responseStatus, responseBody);
    }

    static Claim inProgress(){
        return new Claim(Type.IN_PROGRESS, null, null, null);
    }

    static Claim mismatch(){
        return new Claim(Type.MISMATCH, null, null, null);
    }
}
