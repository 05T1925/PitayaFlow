package dev.pitayaflow.backend.resilience;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

class QuotaGuardServiceTest {
    @Test
    void refundFailureIsMeasuredWithoutMaskingTheSubmissionOrCreditingOtherTickets() {
        var redis = mock(StringRedisTemplate.class);
        var reservation = new QuotaGuardService.Reservation("ticket", "user", "global");
        when(redis.execute(QuotaGuardService.REFUND_SCRIPT, List.of("user", "global"), "ticket"))
                .thenThrow(new DataAccessResourceFailureException("synthetic Redis failure"))
                .thenReturn(1L);
        var registry = new SimpleMeterRegistry();
        var guard = new QuotaGuardService(redis, 1, 1, registry);
        guard.refund(null);
        assertEquals(0L, guard.getRefundErrorCount());
        assertDoesNotThrow(() -> guard.refund(reservation));
        assertEquals(1L, guard.getRefundErrorCount());
        assertEquals(1.0, registry.get("pf_quota_refund_errors_total").counter().count());
        verify(redis).execute(QuotaGuardService.REFUND_SCRIPT, List.of("user", "global"), "ticket");
        verifyNoMoreInteractions(redis);

        guard.refund(reservation);
        assertEquals(1L, guard.getRefundErrorCount());
        assertEquals(1.0, registry.get("pf_quota_refund_errors_total").counter().count());
    }
}
