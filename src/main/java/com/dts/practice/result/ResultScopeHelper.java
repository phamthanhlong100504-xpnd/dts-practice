package com.dts.practice.result;

import com.dts.practice.exception.BusinessException;
import com.dts.practice.security.JwtUserDetails;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class ResultScopeHelper {

    public static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    public static final Set<String> LICENSES = Set.of(
            "A1", "A", "B1", "B", "C1", "C",
            "D1", "D2", "D", "BE", "C1E", "CE", "D1E", "D2E", "DE",
            "A2", "B2", "E", "F"
    );

    private ResultScopeHelper() {}

    public static UUID requireUserId(JwtUserDetails user) {
        if (user == null || user.userId() == null) {
            throw new BusinessException("UNAUTHORIZED", "Authentication required", HttpStatus.UNAUTHORIZED);
        }
        return user.userId();
    }

    public static String requireLicense(String value) {
        if (value == null || !LICENSES.contains(value)) {
            throw invalid("Invalid licenseClass");
        }
        return value;
    }

    public static int parseInt(String value, int min, int max, String field) {
        try {
            int n = Integer.parseInt(value);
            if (n < min || n > max) {
                throw new NumberFormatException();
            }
            return n;
        } catch (NumberFormatException ex) {
            throw invalid("Invalid " + field);
        }
    }

    public static Window analyticsWindow(String period, Instant now) {
        String resolved = (period == null || period.isBlank()) ? "30D" : period;
        Instant start = switch (resolved) {
            case "7D" -> now.minus(Duration.ofDays(7));
            case "30D" -> now.minus(Duration.ofDays(30));
            case "ALL", "ALL_TIME" -> null;
            case "THIS_WEEK" -> now.atZone(ZONE).toLocalDate()
                    .with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
                    .atStartOfDay(ZONE).toInstant();
            case "THIS_MONTH" -> now.atZone(ZONE).toLocalDate()
                    .withDayOfMonth(1)
                    .atStartOfDay(ZONE).toInstant();
            default -> throw invalid("Invalid analytics period");
        };
        return new Window(resolved, start, now, now);
    }

    public static Map<String, Object> readySyncStatus(Instant asOf) {
        var sync = new LinkedHashMap<String, Object>();
        sync.put("sequence", 1L);
        sync.put("asOf", asOf);
        sync.put("receivedAt", asOf);
        sync.put("complete", true);
        sync.put("bankReady", true);
        sync.put("bankVersion", "latest");
        sync.put("status", "READY");
        sync.put("contiguousSequence", 1L);
        sync.put("pendingThrough", 1L);
        return sync;
    }

    public static Map<String, Object> expScopeStub(String licenseClass, Window window) {
        var exp = new LinkedHashMap<String, Object>();
        exp.put("licenseClass", licenseClass);
        exp.put("from", window.from());
        exp.put("to", window.to());
        exp.put("asOf", window.asOf());
        exp.put("sourceWatermark", 1L);
        exp.put("creditFingerprint", "direct-practice-read");
        exp.put("ruleVersion", "DIRECT_PRACTICE_V1");
        return exp;
    }

    public static BusinessException invalid(String message) {
        return new BusinessException("VALIDATION_ERROR", message, HttpStatus.BAD_REQUEST);
    }

    public record Window(String period, Instant from, Instant to, Instant asOf) {}
}
