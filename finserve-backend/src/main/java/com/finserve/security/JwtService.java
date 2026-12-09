package com.finserve.security;

import com.finserve.model.User;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

/**
 * Stateless JWT token service for signing and verifying HS256 bearer tokens.
 */
@Service
public class JwtService {

    private final SecretKey signingKey;
    private final long expirationMs;

    public JwtService(
            @Value("${jwt.secret:finserve_super_secret_jwt_key_for_local_dev_and_hs256_signing_2026}") String secret,
            @Value("${jwt.expiration-ms:604800000}") long expirationMs) {
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            throw new IllegalArgumentException("jwt.secret must be at least 32 bytes (256 bits) for HS256");
        }
        this.signingKey = Keys.hmacShaKeyFor(keyBytes);
        this.expirationMs = expirationMs;
    }

    /**
     * Generates a signed JWT for the authenticated user.
     */
    public String generateToken(User user) {
        Date now = new Date();
        Date expiry = new Date(now.getTime() + expirationMs);

        return Jwts.builder()
                .subject(user.getEmail())
                .claim("id", user.getId())
                .claim("name", user.getName())
                .claim("email", user.getEmail())
                .claim("role", user.getRole().name())
                .issuedAt(now)
                .expiration(expiry)
                .signWith(signingKey)
                .compact();
    }

    /**
     * Validates a JWT and builds a FinServeUserPrincipal from its verified claims.
     */
    public FinServeUserPrincipal parseAndValidate(String token) {
        Claims claims = Jwts.parser()
                .verifyWith(signingKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();

        Number idNum = claims.get("id", Number.class);
        Long id = idNum != null ? idNum.longValue() : null;
        String email = claims.getSubject();
        String name = claims.get("name", String.class);
        String role = claims.get("role", String.class);

        if (id == null || email == null || role == null) {
            throw new JwtException("Missing required claims in JWT");
        }

        return new FinServeUserPrincipal(id, name, email, role);
    }

    /**
     * Checks whether a JWT token is syntactically valid, properly signed, and unexpired.
     */
    public boolean isTokenValid(String token) {
        try {
            parseAndValidate(token);
            return true;
        } catch (JwtException | IllegalArgumentException e) {
            return false;
        }
    }
}
