package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class JobServiceRecoveryQueryTest {
    @Test
    void recoveryQueryExcludesLiveOutboxClaimsAndChecksExpiredClaimCondition() {
        JdbcTemplate db = mock(JdbcTemplate.class);
        AtomicReference<String> sql = new AtomicReference<>();
        doAnswer(invocation -> {
            sql.set(invocation.getArgument(0));
            return List.of();
        }).when(db).query(anyString(), any(RowMapper.class), any(), any(), any());
        JobService service = new JobService(
                db, null, null, null, null, new ObjectMapper(), null, null, null, null, null, null);

        service.recoverableCandidatesAfter(Instant.EPOCH, "", 20);

        assertTrue(sql.get().contains("active_claim.claim_until > CURRENT_TIMESTAMP(3)"));
        assertTrue(sql.get().contains("o.claim_until IS NULL OR o.claim_until <= CURRENT_TIMESTAMP(3)"));
    }
}
