package com.dts.practice.result;

import com.dts.practice.exception.BusinessException;
import com.dts.practice.security.JwtUserDetails;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ResultServiceTest {

    @Mock
    private JdbcTemplate jdbc;

    @Test
    void scopeHelperValidatesLicenseAndWindows() {
        assertEquals("B", ResultScopeHelper.requireLicense("B"));
        assertThrows(BusinessException.class, () -> ResultScopeHelper.requireLicense("UNKNOWN"));

        Instant now = Instant.parse("2026-12-06T00:00:00Z");
        var w7 = ResultScopeHelper.analyticsWindow("7D", now);
        assertEquals("7D", w7.period());
        assertNotNull(w7.from());
        var wAll = ResultScopeHelper.analyticsWindow("ALL", now);
        assertNull(wAll.from());

        UUID uid = UUID.randomUUID();
        assertEquals(uid, ResultScopeHelper.requireUserId(new JwtUserDetails(uid, "u", List.of())));
        assertThrows(BusinessException.class, () -> ResultScopeHelper.requireUserId(null));
    }

    @Test
    void readServiceBuildsOverviewAndCombinedAnalytics() {
        var service = new ResultReadService(jdbc);
        UUID userId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-06T00:00:00Z");

        when(jdbc.queryForMap(contains("total_exams"), eq(userId), eq(userId))).thenReturn(Map.of(
                "total_exams", 3L,
                "passed_exams", 2L,
                "failed_exams", 1L,
                "avg_score", BigDecimal.valueOf(86.67),
                "best_score", BigDecimal.valueOf(96.00),
                "total_seconds", 900L,
                "last_activity_at", Timestamp.from(now)
        ));

        var overview = service.getOverview(userId);
        assertEquals(3L, overview.get("totalExamsTaken"));
        assertEquals(2L, overview.get("passedExams"));
        assertEquals(1L, overview.get("failedExams"));

        when(jdbc.queryForMap(contains("theory_attempts"), any(Object[].class))).thenReturn(Map.of(
                "attempts", 2L,
                "avg_score", BigDecimal.valueOf(85.00),
                "pass_rate", BigDecimal.valueOf(50.00),
                "theory_attempts", 1L,
                "sim_attempts", 1L
        ));
        when(jdbc.queryForList(contains("GROUP BY 1 ORDER BY 1 ASC"), any(Object[].class))).thenReturn(List.of());
        when(jdbc.queryForList(contains("LIMIT 5"), any(Object[].class))).thenReturn(List.of());

        var combined = service.getCombinedAnalytics(userId, "B", "30D", now);
        assertEquals("READY", combined.get("dataStatus"));
        assertEquals("COMBINED", combined.get("performanceMode"));
        assertEquals("B", combined.get("licenseClass"));
        @SuppressWarnings("unchecked")
        var summary = (Map<String, Object>) combined.get("summary");
        assertEquals(2L, summary.get("attempts"));
        assertEquals(0L, summary.get("totalExp"));
    }

    @Test
    void adminServiceBuildsOverviewAndCsv() {
        var adminService = new ResultAdminService(jdbc);
        Instant now = Instant.parse("2026-12-06T00:00:00Z");
        var scope = adminService.parseScope(null, null, "B", "ALL", "ALL", now);

        when(jdbc.queryForMap(anyString(), any(Object[].class))).thenReturn(Map.of(
                "completed_attempts", 10L,
                "passed_attempts", 6L,
                "failed_attempts", 4L,
                "active_learners", 3L,
                "pass_rate", BigDecimal.valueOf(60.00),
                "average_normalized_score", BigDecimal.valueOf(78.50)
        ));
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());

        var overview = adminService.overview(scope, now);
        assertEquals("dts-practice", overview.get("sourceService"));
        assertEquals("READY", overview.get("dataStatus"));

        byte[] csv = adminService.exportCsv(scope, now);
        String text = new String(csv);
        assertTrue(text.contains("dts-practice"));
        assertTrue(text.contains("completedAttempts"));
    }
}
