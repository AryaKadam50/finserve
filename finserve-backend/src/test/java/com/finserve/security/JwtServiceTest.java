package com.finserve.security;

import com.finserve.model.User;
import com.finserve.model.UserRole;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class JwtServiceTest {

    private static final String TEST_SECRET = "finserve_test_jwt_secret_key_must_be_at_least_32_bytes_long_2026";

    @Test
    void generateAndValidateToken_PreservesUserClaims() {
        JwtService jwtService = new JwtService(TEST_SECRET, 3600000);

        User user = new User();
        user.setId(42L);
        user.setName("Arya Kadam");
        user.setEmail("arya@finserve.com");
        user.setRole(UserRole.USER);

        String token = jwtService.generateToken(user);
        assertNotNull(token);
        assertTrue(jwtService.isTokenValid(token));

        FinServeUserPrincipal principal = jwtService.parseAndValidate(token);
        assertEquals(42L, principal.getId());
        assertEquals("Arya Kadam", principal.getName());
        assertEquals("arya@finserve.com", principal.getEmail());
        assertEquals("USER", principal.getRole());
        assertFalse(principal.isAdmin());
    }

    @Test
    void tamperedOrExpiredToken_IsRejected() {
        JwtService jwtService = new JwtService(TEST_SECRET, 3600000);
        User user = new User();
        user.setId(1L);
        user.setName("Admin");
        user.setEmail("admin@finserve.com");
        user.setRole(UserRole.ADMIN);

        String token = jwtService.generateToken(user);
        String tampered = token.substring(0, token.length() - 4) + "xxxx";
        assertFalse(jwtService.isTokenValid(tampered));

        JwtService expiredJwtService = new JwtService(TEST_SECRET, -1000);
        String expiredToken = expiredJwtService.generateToken(user);
        assertFalse(jwtService.isTokenValid(expiredToken));
    }
}
