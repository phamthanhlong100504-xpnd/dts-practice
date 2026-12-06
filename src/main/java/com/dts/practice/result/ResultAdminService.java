package com.dts.practice.result;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

@Service
@Transactional(readOnly = true)
public class ResultAdminService {

    private static final String SUMMARY_SELECT = """
            COUNT(*) FILTER (WHERE result IN ('PASSED', 'FAILED'))::bigint AS completed_attempts,
            COUNT(*) FILTER (WHERE result = 'PASSED')::bigint AS passed_attempts,
            COUNT(*) FILTER (WHERE result = 'FAILED')::bigint AS failed_attempts,
            COUNT(DISTINCT user_id)::bigint AS active_learners,
            ROUND(100.0 * COUNT(*) FILTER (WHERE result = 'PASSED') / NULLIF(COUNT(*) FILTER (WHERE result IN ('PASSED', 'FAILED')), 0), 2) AS pass_rate,
            ROUND(AVG(normalized_score), 2) AS average_normalized_score
            """;

    private static final String THEORY_ADMIN_FACTS = """
            SELECT
                e.user_id,
                CASE WHEN e.preset_exam_set_id IS NOT NULL THEN 'PRESET_EXAM' ELSE 'RANDOM_EXAM' END AS activity_type,
                e.completed_at,
                CASE WHEN (COALESCE(e.correct_count, 0) >= CASE e.exam_type
                    WHEN 'A1' THEN 21 WHEN 'A' THEN 23 WHEN 'B' THEN 27 WHEN 'C1' THEN 32 WHEN 'C' THEN 36 ELSE 41 END
                    AND NOT EXISTS (
                        SELECT 1 FROM exam_answers ea
                        WHERE ea.exam_id = e.id AND ea.question_id = e.critical_question_id AND COALESCE(ea.is_correct, FALSE) = FALSE
                    )) THEN 'PASSED' ELSE 'FAILED' END AS result,
                ROUND(COALESCE(e.correct_count, 0)::numeric * 100 / NULLIF(e.total_questions, 0), 5) AS normalized_score,
                'THEORY'::text AS module
            FROM exams e
            WHERE e.mode = 'EXAM'
              AND e.status IN ('COMPLETED', 'TIMEOUT')
              AND e.completed_at IS NOT NULL
              AND e.total_questions > 0
              AND e.completed_at >= ? AND e.completed_at < ?
              AND (?::text IS NULL OR e.exam_type = ?)
              AND (?::text IS NULL OR CASE WHEN e.preset_exam_set_id IS NOT NULL THEN 'PRESET_EXAM' ELSE 'RANDOM_EXAM' END = ?)
            """;

    private static final String SIMULATION_ADMIN_FACTS = """
            SELECT
                s.user_id,
                CASE WHEN s.mode = 'PRESET' THEN 'SIM_PRESET_EXAM' ELSE 'SIM_RANDOM_EXAM' END AS activity_type,
                COALESCE(s.result_completed_at, s.completed_at) AS completed_at,
                COALESCE(s.result_status, 'FAILED') AS result,
                ROUND(COALESCE(s.total_score, 0)::numeric * 100 / 50, 5) AS normalized_score,
                'SIMULATION'::text AS module
            FROM simulation_exam_sessions s
            WHERE s.status = 'COMPLETED'
              AND COALESCE(s.result_completed_at, s.completed_at) IS NOT NULL
              AND COALESCE(s.result_completed_at, s.completed_at) >= ?
              AND COALESCE(s.result_completed_at, s.completed_at) < ?
              AND (?::text IS NULL OR s.license_class = ?)
              AND (?::text IS NULL OR CASE WHEN s.mode = 'PRESET' THEN 'SIM_PRESET_EXAM' ELSE 'SIM_RANDOM_EXAM' END = ?)
            """;

    private final JdbcTemplate jdbc;

    public ResultAdminService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Scope parseScope(Instant from, Instant to, String licenseClass, String module, String examMode, Instant now) {
        Instant effectiveTo = to != null ? to : now;
        Instant effectiveFrom = from != null ? from : effectiveTo.minus(Duration.ofDays(30));
        if (!effectiveFrom.isBefore(effectiveTo)
                || effectiveTo.isAfter(now.plusSeconds(60))
                || Duration.between(effectiveFrom, effectiveTo).compareTo(Duration.ofDays(366)) > 0) {
            throw ResultScopeHelper.invalid("Invalid reporting interval");
        }
        String license = (licenseClass == null || licenseClass.isBlank()) ? null : ResultScopeHelper.requireLicense(licenseClass);
        String resolvedModule = (module == null || module.isBlank()) ? "ALL" : module;
        String resolvedMode = (examMode == null || examMode.isBlank()) ? "ALL" : examMode;
        if (!Set.of("ALL", "THEORY", "SIMULATION").contains(resolvedModule)) {
            throw ResultScopeHelper.invalid("Invalid module");
        }
        if (!Set.of("ALL", "RANDOM", "PRESET", "OFFICIAL").contains(resolvedMode)) {
            throw ResultScopeHelper.invalid("Invalid examMode");
        }
        return new Scope(effectiveFrom, effectiveTo, license, resolvedModule, resolvedMode);
    }

    public Map<String, Object> overview(Scope s, Instant now) {
        var out = meta(s, now);
        var args = new ArrayList<Object>();
        String sql = factsCte(s, args) + "SELECT " + SUMMARY_SELECT + " FROM facts";
        out.put("summary", summaryFromRow(jdbc.queryForMap(sql, args.toArray())));
        out.put("warnings", List.of());
        return out;
    }

    public Map<String, Object> trends(Scope s, Instant now) {
        var out = meta(s, now);
        var args = new ArrayList<Object>();
        String sql = factsCte(s, args) +
                "SELECT (completed_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS day, " + SUMMARY_SELECT +
                " FROM facts GROUP BY 1 ORDER BY 1 ASC";
        var days = new ArrayList<Map<String, Object>>();
        for (var r : jdbc.queryForList(sql, args.toArray())) {
            Object rawDay = r.get("day");
            LocalDate day = rawDay instanceof java.sql.Date d ? d.toLocalDate()
                    : rawDay instanceof LocalDate ld ? ld : LocalDate.parse(String.valueOf(rawDay));
            var row = new LinkedHashMap<String, Object>();
            row.put("date", day.toString());
            row.putAll(summaryFromRow(r));
            days.add(row);
        }
        out.put("dailyTrend", days);
        return out;
    }

    public Map<String, Object> breakdown(Scope s, Instant now) {
        var out = meta(s, now);
        var args = new ArrayList<Object>();
        String sql = factsCte(s, args) +
                "SELECT module || '/' || activity_type AS source_group, " + SUMMARY_SELECT +
                " FROM facts GROUP BY 1 ORDER BY 1 ASC";
        var items = new ArrayList<Map<String, Object>>();
        for (var r : jdbc.queryForList(sql, args.toArray())) {
            var item = new LinkedHashMap<String, Object>();
            item.put("sourceGroup", String.valueOf(r.get("source_group")));
            item.putAll(summaryFromRow(r));
            items.add(item);
        }
        out.put("items", items);
        return out;
    }

    @SuppressWarnings("unchecked")
    public byte[] exportCsv(Scope s, Instant now) {
        Map<String, Object> metaOverview = overview(s, now);
        Map<String, Object> trend = trends(s, now);
        Map<String, Object> breakdownMap = breakdown(s, now);
        Map<String, Object> summary = (Map<String, Object>) metaOverview.get("summary");
        List<Map<String, Object>> daily = (List<Map<String, Object>>) trend.get("dailyTrend");
        List<Map<String, Object>> groups = (List<Map<String, Object>>) breakdownMap.get("items");

        var b = new StringBuilder();
        b.append(line("Báo cáo kết quả DTS", "Nguồn", metaOverview.get("sourceService")));
        b.append(line("Từ", metaOverview.get("from"), "Đến", metaOverview.get("to")));
        b.append(line("Hạng GPLX", metaOverview.get("licenseClass"), "Hoạt động", metaOverview.get("module"), "Loại thi", metaOverview.get("examMode")));
        b.append(line("Trạng thái dữ liệu", metaOverview.get("dataStatus"), "Cập nhật", metaOverview.get("asOf")));
        b.append(line("Chỉ số", "Giá trị"));
        for (String key : List.of("completedAttempts", "passedAttempts", "failedAttempts", "passRate", "averageNormalizedScore", "activeLearners")) {
            b.append(line(key, summary.get(key)));
        }
        b.append(line("Xu hướng ngày", "Phiên hoàn thành", "Phiên đạt", "Tỷ lệ đạt"));
        for (var row : daily) {
            b.append(line(row.get("date"), row.get("completedAttempts"), row.get("passedAttempts"), row.get("passRate")));
        }
        b.append(line("Nhóm nguồn", "Phiên hoàn thành", "Phiên đạt", "Tỷ lệ đạt"));
        for (var row : groups) {
            b.append(line(row.get("sourceGroup"), row.get("completedAttempts"), row.get("passedAttempts"), row.get("passRate")));
        }
        return ("\ufeff" + b).getBytes(StandardCharsets.UTF_8);
    }

    private String factsCte(Scope scope, List<Object> args) {
        var branches = new ArrayList<String>();
        if (!"SIMULATION".equals(scope.module()) && !"OFFICIAL".equals(scope.examMode())) {
            branches.add(THEORY_ADMIN_FACTS);
            String mode = switch (scope.examMode()) {
                case "RANDOM" -> "RANDOM_EXAM";
                case "PRESET" -> "PRESET_EXAM";
                default -> null;
            };
            args.add(Timestamp.from(scope.from()));
            args.add(Timestamp.from(scope.to()));
            args.add(scope.licenseClass());
            args.add(scope.licenseClass());
            args.add(mode);
            args.add(mode);
        }
        if (!"THEORY".equals(scope.module()) && !"OFFICIAL".equals(scope.examMode())) {
            branches.add(SIMULATION_ADMIN_FACTS);
            String mode = switch (scope.examMode()) {
                case "RANDOM" -> "SIM_RANDOM_EXAM";
                case "PRESET" -> "SIM_PRESET_EXAM";
                default -> null;
            };
            args.add(Timestamp.from(scope.from()));
            args.add(Timestamp.from(scope.to()));
            args.add(scope.licenseClass());
            args.add(scope.licenseClass());
            args.add(mode);
            args.add(mode);
        }
        if (branches.isEmpty()) {
            return "WITH facts AS (SELECT NULL::uuid AS user_id, NULL::text AS activity_type, NULL::timestamptz AS completed_at, NULL::text AS result, NULL::numeric AS normalized_score, NULL::text AS module WHERE FALSE) ";
        }
        return "WITH facts AS (" + String.join(" UNION ALL ", branches) + ") ";
    }

    private Map<String, Object> meta(Scope s, Instant now) {
        var out = new LinkedHashMap<String, Object>();
        out.put("from", s.from());
        out.put("to", s.to());
        out.put("timezone", ResultScopeHelper.ZONE.toString());
        out.put("licenseClass", s.licenseClass());
        out.put("module", s.module());
        out.put("examMode", s.examMode());
        out.put("asOf", now);
        out.put("sourceService", "dts-practice");
        out.put("dataStatus", "READY");
        return out;
    }

    private static Map<String, Object> summaryFromRow(Map<String, Object> r) {
        var summary = new LinkedHashMap<String, Object>();
        summary.put("completedAttempts", ((Number) r.get("completed_attempts")).longValue());
        summary.put("passedAttempts", ((Number) r.get("passed_attempts")).longValue());
        summary.put("failedAttempts", ((Number) r.get("failed_attempts")).longValue());
        summary.put("activeLearners", ((Number) r.get("active_learners")).longValue());
        summary.put("passRate", r.get("pass_rate"));
        summary.put("averageNormalizedScore", r.get("average_normalized_score"));
        return summary;
    }

    private static String cell(Object item) {
        String s = item == null ? "" : String.valueOf(item).replace("\r", " ").replace("\n", " ");
        String leading = s.stripLeading();
        if ((!s.isEmpty() && "\t\r".indexOf(s.charAt(0)) >= 0)
                || (!leading.isEmpty() && "=+-@\t\r".indexOf(leading.charAt(0)) >= 0)) {
            s = "'" + s;
        }
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private static String line(Object... cells) {
        var entries = new String[cells.length];
        for (int i = 0; i < cells.length; i++) entries[i] = cell(cells[i]);
        return String.join(",", entries) + "\r\n";
    }

    public record Scope(Instant from, Instant to, String licenseClass, String module, String examMode) {}
}
