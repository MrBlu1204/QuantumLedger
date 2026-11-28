package com.quantumledger.app.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** SHA-256 (hex) of method + path + body: identifies "the same request". */
public final class RequestFingerprint {

    private RequestFingerprint() {}

    public static String of(String method, String path, String body){
        String canonical = method + "\n" + path + "\n" + (body == null ? "" : body);

        try{
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));

            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e){
            throw new IllegalStateException("SHA-246 is not available", e);
        }
    }
}
