package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

class IdentityServiceBootstrapTest {
    private static final String PLACEHOLDER = "replace-with-a-local-bootstrap-token-of-32-chars";
    private static final String TOKEN = "unit-" + "test-" + "bootstrap-" + "token-1234567890";

    @Test
    void placeholderAndUniformBootstrapTokensAreRejected() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        IdentityService placeholder = new IdentityService(db, redis, PLACEHOLDER, (raw, hash) -> true, "OPEN");
        IdentityService uniform = new IdentityService(db, redis, "a".repeat(32), (raw, hash) -> true, "OPEN");

        assertEquals(HttpStatus.UNAUTHORIZED,
                assertThrows(ApiError.class, () -> placeholder.bootstrap(PLACEHOLDER, "admin", "password-password"))
                        .getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED,
                assertThrows(ApiError.class, () -> uniform.bootstrap("a".repeat(32), "admin", "password-password"))
                        .getStatusCode());
        verifyNoInteractions(db);
    }

    @Test
    void ordinaryUserDoesNotBlockFirstAdministratorBootstrap() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForObject("SELECT COUNT(*) FROM pf_user WHERE role='ADMIN'", Integer.class)).thenReturn(0);
        IdentityService identity = new IdentityService(
                db, mock(StringRedisTemplate.class), TOKEN, (raw, hash) -> true, "OPEN");

        identity.bootstrap(TOKEN, "first_admin", "password-password");

        verify(db).queryForObject("SELECT COUNT(*) FROM pf_user WHERE role='ADMIN'", Integer.class);
        verify(db).update(anyString(), eq("first_admin"), anyString(), eq("ADMIN"), eq(null));
    }

    @Test
    void existingAdministratorMakesBootstrapIdempotentlyConflict() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        when(db.queryForObject("SELECT COUNT(*) FROM pf_user WHERE role='ADMIN'", Integer.class)).thenReturn(1);
        IdentityService identity = new IdentityService(
                db, mock(StringRedisTemplate.class), TOKEN, (raw, hash) -> true, "OPEN");

        ApiError error = assertThrows(ApiError.class,
                () -> identity.bootstrap(TOKEN, "second_admin", "password-password"));

        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        verify(db).queryForObject("SELECT COUNT(*) FROM pf_user WHERE role='ADMIN'", Integer.class);
    }
}
