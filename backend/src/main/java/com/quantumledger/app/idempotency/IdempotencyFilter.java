package com.quantumledger.app.idempotency;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Makes POST requests to the protected paths idempotent when the client sends an Idempotency-Key.
 * Not a @Component on purpose: SecurityConfig creates it and puts it in the security chain, so it
 * runs once, after the JWT has been checked.
 */
public class IdempotencyFilter extends OncePerRequestFilter {

    public static final String HEADER = "Idempotency-Key";
    public static final String REPLAYED_HEADER = "Idempotent-Replayed";

    private final IdempotencyService service;
    private final List<String> protectedPatterns;
    private final AntPathMatcher matcher = new AntPathMatcher();

    public IdempotencyFilter(IdempotencyService service, List<String> protectedPatterns) {
        for (String pattern : protectedPatterns) {
            if (!pattern.startsWith("/")) {
                throw new IllegalArgumentException("protected path pattern must start with '/': " + pattern);
            }
        }

        this.service = service;
        this.protectedPatterns = List.copyOf(protectedPatterns);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request){
        return !"POST".equals(request.getMethod())
                || protectedPatterns.stream().noneMatch(p -> matcher.match(p, request.getRequestURI()));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {


        String key = request.getHeader(HEADER);
        Long userId = currentUserId();

        //logger.warn("IDEM key=" + key + " userId=" + userId);

        if (userId == null) {                       // not logged in: security answers with 401
            chain.doFilter(request, response);
            return;
        }
        if (key == null) {
            writeError(response, 400, "MISSING_IDEMPOTENCY_KEY",
                    "The Idempotency-Key header is required for this request");
            return;
        }

        if(key.isBlank() || key.length() > IdempotencyKey.MAX_KEY_LENGTH) {
            writeError(response, 400, "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key must be 1 to " + IdempotencyKey.MAX_KEY_LENGTH + " characters");
            return;
        }

        CachedBodyRequest cached = new CachedBodyRequest(request);
        String hash = RequestFingerprint.of(request.getMethod(), request.getRequestURI(), cached.bodyAsString());

        Claim claim = service.claim(userId, key, hash);
        switch (claim.type()) {
            case REPLAY -> writeReplay(response, claim);
            case IN_PROGRESS -> {
                response.setHeader("Retry-After", "1");
                writeError(response, 409, "IDEMPOTENCY_KEY_IN_PROGRESS",
                        "The first request with this key is still being processed");
            }
            case MISMATCH -> writeError(response, 422, "IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used with a different request");
            case STARTED -> runAndRecord(cached, response, chain, claim.idempotencyId());
        }
    }

    private void runAndRecord(CachedBodyRequest request, HttpServletResponse response,
                              FilterChain chain, Long idempotencyId) throws ServletException, IOException {
        ContentCachingResponseWrapper wrapped = new ContentCachingResponseWrapper(response);

        // If this throws, the outcome is unknown: the key deliberately stays IN_PROGRESS.
        chain.doFilter(request, wrapped);

        int status = wrapped.getStatus();
        if (status == 400 || status == 503) {
            service.release(idempotencyId);     // nothing happened: let the client retry with this key
        } else {
            service.complete(idempotencyId, status,
                    new String(wrapped.getContentAsByteArray(), StandardCharsets.UTF_8));
        }
        wrapped.copyBodyToResponse();           // only now does the client get the answer
    }

    private Long currentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof JwtAuthenticationToken jwtAuth) {
            return Long.parseLong(jwtAuth.getToken().getSubject());
        }
        return null;
    }

    private void writeReplay(HttpServletResponse response, Claim claim) throws IOException {
        response.setStatus(claim.responseStatus());
        response.setHeader(REPLAYED_HEADER, "true");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(claim.responseBody());
    }

    private void writeError(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"error\":\"" + code + "\",\"message\":\"" + message + "\"}");
    }

}
