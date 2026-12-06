package com.dts.practice.result;

import com.dts.practice.exception.BusinessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
@Transactional(readOnly = true)
public class ResultReadService {

    private static final String THEORY_PASSED_SQL = """
            (COALESCE(e.correct_count, 0) >= CASE e.exam_type
                WHEN 'A1' THEN 21
                WHEN 'A' THEN 23
                WHEN 'B' THEN 27
                WHEN 'C1' THEN 32
                WHEN 'C' THEN 36
                ELSE 41
            END AND NOT EXISTS (
                SELECT 1 FROM exam_answers ea
                WHERE ea.exam_id = e.id
                  AND ea.question_id = e.critical_question_id
                  AND COALESCE(ea.is_correct, FALSE) = FALSE
            ))
            """;

    private static final String THEORY_FACTS_SQL = """
            SELECT
                e.id AS result_id,
                'PRACTICE_SESSION'::text AS source_type,
                e.id AS source_id,
                'THEORY'::text AS module,
                CASE WHEN e.preset_exam_set_id IS NOT NULL THEN 'PRESET_EXAM' ELSE 'RANDOM_EXAM' END AS activity_type,
                COALESCE(p.title,
                    CASE WHEN e.preset_exam_set_id IS NOT NULL THEN 'Bộ đề ' || e.exam_type
                         ELSE 'Thi thử ngẫu nhiên ' || e.exam_type END
                ) AS display_title,
                e.exam_type AS license_class,
                COALESCE(e.correct_count, 0)::int AS correct_count,
                e.total_questions::int AS question_count,
                COALESCE(e.correct_count, 0)::numeric AS source_score,
                e.total_questions::numeric AS source_max_score,
                ROUND(COALESCE(e.correct_count, 0)::numeric * 100.0 / NULLIF(e.total_questions, 0), 2) AS normalized_score,
                CASE WHEN """ + THEORY_PASSED_SQL + """
                     THEN 'PASSED' ELSE 'FAILED' END AS result,
                e.started_at,
                e.completed_at,
                GREATEST(0, EXTRACT(EPOCH FROM (e.completed_at - e.started_at))::int) AS duration_seconds,
                e.preset_exam_set_id AS target_id,
                NULL::uuid AS preset_set_id,
                NULL::uuid AS preset_version_id,
                e.bank_version,
                NULL::text AS scoring_version
            FROM exams e
            LEFT JOIN preset_exam_sets p ON p.id = e.preset_exam_set_id
            WHERE e.user_id = ?
              AND e.mode = 'EXAM'
              AND e.status IN ('COMPLETED', 'TIMEOUT')
              AND e.completed_at IS NOT NULL
              AND e.total_questions > 0
            """;

    private static final String SIMULATION_FACTS_SQL = """
            SELECT
                s.id AS result_id,
                'SIMULATION_SESSION'::text AS source_type,
                s.id AS source_id,
                'SIMULATION'::text AS module,
                CASE WHEN s.mode = 'PRESET' THEN 'SIM_PRESET_EXAM' ELSE 'SIM_RANDOM_EXAM' END AS activity_type,
                COALESCE(NULLIF(s.preset_snapshot->>'title', ''),
                    CASE WHEN s.mode = 'PRESET' THEN 'Bộ đề mô phỏng ' || s.license_class
                         ELSE 'Thi thử mô phỏng ngẫu nhiên ' || s.license_class END
                ) AS display_title,
                s.license_class,
                COALESCE(s.total_score, 0)::int AS correct_count,
                50 AS question_count,
                COALESCE(s.total_score, 0)::numeric AS source_score,
                50::numeric AS source_max_score,
                ROUND(COALESCE(s.total_score, 0)::numeric * 100.0 / 50.0, 2) AS normalized_score,
                COALESCE(s.result_status, 'FAILED') AS result,
                COALESCE(s.started_at, s.created_at) AS started_at,
                COALESCE(s.result_completed_at, s.completed_at) AS completed_at,
                GREATEST(0, EXTRACT(EPOCH FROM (COALESCE(s.result_completed_at, s.completed_at) - COALESCE(s.started_at, s.created_at)))::int) AS duration_seconds,
                COALESCE(s.preset_set_id, s.id) AS target_id,
                s.preset_set_id,
                s.preset_version_id,
                s.bank_version,
                s.scoring_version
            FROM simulation_exam_sessions s
            WHERE s.user_id = ?
              AND s.status = 'COMPLETED'
              AND COALESCE(s.result_completed_at, s.completed_at) IS NOT NULL
            """;

    private final JdbcTemplate jdbc;

    public ResultReadService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Timestamp ts(Instant t) {
        return t == null ? null : Timestamp.from(t);
    }

    private static Instant instant(Object v) {
        if (v instanceof Timestamp t) return t.toInstant();
        if (v instanceof Instant i) return i;
        return null;
    }

    private static BigDecimal decimal(Object v) {
        if (v == null) return null;
        if (v instanceof BigDecimal bd) return bd.setScale(2, RoundingMode.HALF_UP);
        return BigDecimal.valueOf(((Number) v).doubleValue()).setScale(2, RoundingMode.HALF_UP);
    }

    private static Map<String, Object> sourceResultMap(String sourceType, UUID sourceId, String licenseClass) {
        var ref = new LinkedHashMap<String, Object>();
        ref.put("sourceType", sourceType);
        ref.put("sourceId", sourceId);
        ref.put("licenseClass", licenseClass);
        if ("SIMULATION_SESSION".equals(sourceType)) {
            ref.put("resultPath", "/practice/simulations/exams/" + sourceId + "/result");
            ref.put("reviewPath", "/practice/simulations/exams/" + sourceId + "/review");
            ref.put("resultApiPath", "/api/practice/v1/simulation-exams/sessions/" + sourceId + "/result?licenseClass=" + licenseClass);
            ref.put("reviewApiPath", "/api/practice/v1/simulation-exams/sessions/" + sourceId + "/review?licenseClass=" + licenseClass);
        } else {
            ref.put("resultPath", "/practice/result/" + sourceId);
            ref.put("reviewPath", "/practice/result/" + sourceId);
            ref.put("resultApiPath", "/api/practice/v1/exams/" + sourceId + "/result");
            ref.put("reviewApiPath", "/api/practice/v1/exams/" + sourceId + "/result");
        }
        return ref;
    }

    public Map<String, Object> getOverview(UUID userId) {
        String sql = "WITH all_facts AS (" + THEORY_FACTS_SQL + " UNION ALL " + SIMULATION_FACTS_SQL + ") " +
                "SELECT COUNT(*)::bigint AS total_exams, " +
                "COUNT(*) FILTER (WHERE result = 'PASSED')::bigint AS passed_exams, " +
                "COUNT(*) FILTER (WHERE result = 'FAILED')::bigint AS failed_exams, " +
                "ROUND(AVG(normalized_score), 2) AS avg_score, " +
                "ROUND(MAX(normalized_score), 2) AS best_score, " +
                "COALESCE(SUM(duration_seconds), 0)::bigint AS total_seconds, " +
                "MAX(completed_at) AS last_activity_at " +
                "FROM all_facts";
        var row = jdbc.queryForMap(sql, userId, userId);
        long total = ((Number) row.get("total_exams")).longValue();
        var out = new LinkedHashMap<String, Object>();
        out.put("completedPrograms", 0L);
        out.put("inProgressPrograms", 0L);
        out.put("completedChapters", 0L);
        out.put("completedLessons", 0L);
        out.put("averageScore", decimal(row.get("avg_score")));
        out.put("bestScore", decimal(row.get("best_score")));
        out.put("totalLearningTimeSeconds", ((Number) row.get("total_seconds")).longValue());
        out.put("totalAttempts", total);
        out.put("totalExamsTaken", total);
        out.put("passedExams", ((Number) row.get("passed_exams")).longValue());
        out.put("failedExams", ((Number) row.get("failed_exams")).longValue());
        out.put("lastActivityAt", instant(row.get("last_activity_at")));
        return out;
    }

    public Map<String, Object> getStatistics(UUID userId, Instant from, Instant to, String interval) {
        Instant now = Instant.now();
        Instant effectiveTo = to != null ? to : now;
        Instant effectiveFrom = from != null ? from : effectiveTo.minus(30, ChronoUnit.DAYS);
        String sql = "WITH all_facts AS (" + THEORY_FACTS_SQL + " UNION ALL " + SIMULATION_FACTS_SQL + ") " +
                "SELECT (completed_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS day, " +
                "ROUND(AVG(normalized_score), 2) AS avg_score, " +
                "COALESCE(SUM(duration_seconds), 0)::bigint AS duration_seconds, " +
                "COUNT(*)::bigint AS attempts, " +
                "COUNT(*) FILTER (WHERE result = 'PASSED')::bigint AS completed " +
                "FROM all_facts WHERE completed_at >= ? AND completed_at <= ? " +
                "GROUP BY 1 ORDER BY 1 ASC";
        var rows = jdbc.queryForList(sql, userId, userId, ts(effectiveFrom), ts(effectiveTo));
        var scoreTrend = new ArrayList<Map<String, Object>>();
        var studyTimeTrend = new ArrayList<Map<String, Object>>();
        var attemptTrend = new ArrayList<Map<String, Object>>();
        var completionTrend = new ArrayList<Map<String, Object>>();
        for (var r : rows) {
            String day = String.valueOf(r.get("day"));
            scoreTrend.add(Map.of("date", day, "averageScore", decimal(r.get("avg_score")) != null ? decimal(r.get("avg_score")) : BigDecimal.ZERO));
            studyTimeTrend.add(Map.of("date", day, "durationSeconds", ((Number) r.get("duration_seconds")).longValue()));
            attemptTrend.add(Map.of("date", day, "attempts", ((Number) r.get("attempts")).longValue()));
            completionTrend.add(Map.of("date", day, "completed", ((Number) r.get("completed")).longValue()));
        }
        return Map.of(
                "scoreTrend", scoreTrend,
                "studyTimeTrend", studyTimeTrend,
                "attemptTrend", attemptTrend,
                "completionTrend", completionTrend
        );
    }

    public Map<String, Object> getSummaries(UUID userId, int page, int size) {
        var out = new LinkedHashMap<String, Object>();
        out.put("content", List.of());
        out.put("totalElements", 0L);
        out.put("totalPages", 0);
        out.put("number", page);
        out.put("size", size);
        return out;
    }

    public Map<String, Object> getSummaryStatus(UUID userId) {
        return Map.of("completed", 0L, "inProgress", 0L, "notStarted", 0L);
    }

    public Map<String, Object> getSummaryProgress(UUID userId, String targetType) {
        var out = new LinkedHashMap<String, Object>();
        out.put("targetType", targetType != null ? targetType : "EXAM");
        out.put("total", 0L);
        out.put("completed", 0L);
        out.put("inProgress", 0L);
        out.put("notStarted", 0L);
        out.put("completionRate", BigDecimal.ZERO);
        out.put("averageProgress", BigDecimal.ZERO);
        return out;
    }

    public Map<String, Object> getHistory(
            UUID userId,
            String targetType,
            UUID targetId,
            String result,
            String activityType,
            String licenseClass,
            Instant from,
            Instant to,
            int page,
            int size,
            String sortDirection) {
        var args = new ArrayList<Object>();
        args.add(userId);
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (targetType != null && !targetType.isBlank() && !"EXAM".equalsIgnoreCase(targetType)) {
            where.append(" AND FALSE");
        }
        if (targetId != null) {
            where.append(" AND (target_id = ? OR source_id = ?)");
            args.add(targetId);
            args.add(targetId);
        }
        if (result != null && !result.isBlank()) {
            where.append(" AND result = ?");
            args.add(result.toUpperCase(Locale.ROOT));
        }
        if (activityType != null && !activityType.isBlank()) {
            where.append(" AND activity_type = ?");
            args.add(activityType);
        }
        if (licenseClass != null && !licenseClass.isBlank()) {
            where.append(" AND license_class = ?");
            args.add(licenseClass);
        }
        if (from != null) {
            where.append(" AND completed_at >= ?");
            args.add(ts(from));
        }
        if (to != null) {
            where.append(" AND completed_at <= ?");
            args.add(ts(to));
        }

        String baseCte = "WITH facts AS (" + THEORY_FACTS_SQL + ") ";
        Long total = jdbc.queryForObject(baseCte + "SELECT COUNT(*) FROM facts" + where, Long.class, args.toArray());
        long totalElements = total != null ? total : 0L;

        String dir = "ASC".equalsIgnoreCase(sortDirection) ? "ASC" : "DESC";
        var queryArgs = new ArrayList<Object>(args);
        queryArgs.add(size);
        queryArgs.add((long) page * size);
        var rows = jdbc.queryForList(
                baseCte + "SELECT * FROM facts" + where + " ORDER BY completed_at " + dir + ", source_id " + dir + " LIMIT ? OFFSET ?",
                queryArgs.toArray()
        );

        var content = new ArrayList<Map<String, Object>>(rows.size());
        for (var r : rows) {
            content.add(toHistoryItem(r));
        }
        int totalPages = totalElements == 0 ? 0 : (int) ((totalElements + size - 1) / size);
        var pageResp = new LinkedHashMap<String, Object>();
        pageResp.put("content", content);
        pageResp.put("totalElements", totalElements);
        pageResp.put("totalPages", totalPages);
        pageResp.put("number", page);
        pageResp.put("size", size);
        pageResp.put("first", page == 0);
        pageResp.put("last", page + 1 >= totalPages);
        return pageResp;
    }

    public Map<String, Object> getHistoryDetail(UUID userId, UUID resultId) {
        String sql = "WITH facts AS (" + THEORY_FACTS_SQL + " UNION ALL " + SIMULATION_FACTS_SQL + ") " +
                "SELECT * FROM facts WHERE result_id = ? LIMIT 1";
        var rows = jdbc.queryForList(sql, userId, userId, resultId);
        if (rows.isEmpty()) {
            throw new BusinessException("NOT_FOUND", "Result history not found", HttpStatus.NOT_FOUND);
        }
        var item = new LinkedHashMap<String, Object>(toHistoryItem(rows.getFirst()));
        item.put("resultSnapshot", Map.of());
        item.put("metadata", Map.of());
        return item;
    }

    public List<Map<String, Object>> getRecentActivities(UUID userId, int limit) {
        int clamped = Math.max(1, Math.min(limit, 50));
        String sql = "WITH facts AS (" + THEORY_FACTS_SQL + " UNION ALL " + SIMULATION_FACTS_SQL + ") " +
                "SELECT * FROM facts ORDER BY completed_at DESC LIMIT ?";
        var rows = jdbc.queryForList(sql, userId, userId, clamped);
        var list = new ArrayList<Map<String, Object>>(rows.size());
        for (var r : rows) {
            UUID id = (UUID) r.get("result_id");
            String sourceType = String.valueOf(r.get("source_type"));
            String licenseClass = String.valueOf(r.get("license_class"));
            var item = new LinkedHashMap<String, Object>();
            item.put("id", id);
            item.put("sourceType", sourceType);
            item.put("sourceId", id);
            item.put("activityType", r.get("activity_type"));
            item.put("displayTitle", r.get("display_title"));
            item.put("licenseClass", licenseClass);
            item.put("result", r.get("result"));
            item.put("score", decimal(r.get("source_score")));
            item.put("maxScore", decimal(r.get("source_max_score")));
            item.put("completedAt", instant(r.get("completed_at")));
            item.put("sourceResult", sourceResultMap(sourceType, id, licenseClass));
            list.add(item);
        }
        return list;
    }

    public Map<String, Object> getTheoryAnalytics(UUID userId, String licenseClass, String period) {
        String license = (licenseClass != null && !licenseClass.isBlank()) ? ResultScopeHelper.requireLicense(licenseClass) : null;
        Instant now = Instant.now();
        ResultScopeHelper.Window window = ResultScopeHelper.analyticsWindow(period, now);

        var args = new ArrayList<Object>();
        args.add(userId);
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (license != null) {
            where.append(" AND license_class = ?");
            args.add(license);
        }
        if (window.from() != null) {
            where.append(" AND completed_at >= ?");
            args.add(ts(window.from()));
        }
        where.append(" AND completed_at <= ?");
        args.add(ts(window.to()));

        String cte = "WITH facts AS (" + THEORY_FACTS_SQL + ") ";
        var sumRow = jdbc.queryForMap(cte +
                "SELECT COUNT(*)::bigint AS attempts, " +
                "ROUND(AVG(normalized_score), 2) AS avg_score, " +
                "ROUND(100.0 * COUNT(*) FILTER (WHERE result = 'PASSED') / NULLIF(COUNT(*), 0), 2) AS pass_rate, " +
                "COALESCE(SUM(correct_count), 0)::bigint AS correct_sum, " +
                "COALESCE(SUM(question_count), 0)::bigint AS question_sum " +
                "FROM facts" + where, args.toArray());

        long correctSum = ((Number) sumRow.get("correct_sum")).longValue();
        long questionSum = ((Number) sumRow.get("question_sum")).longValue();
        BigDecimal accuracy = questionSum > 0
                ? BigDecimal.valueOf(correctSum * 100.0 / questionSum).setScale(2, RoundingMode.HALF_UP)
                : null;

        var summary = new LinkedHashMap<String, Object>();
        summary.put("averageScore", decimal(sumRow.get("avg_score")));
        summary.put("maxScore", 100);
        summary.put("scoreBasis", "NORMALIZED_PERCENT_100");
        summary.put("passRate", decimal(sumRow.get("pass_rate")));
        summary.put("accuracyRate", accuracy);
        summary.put("attempts", ((Number) sumRow.get("attempts")).longValue());
        summary.put("correctCount", correctSum);
        summary.put("questionCount", questionSum);

        var trendRows = jdbc.queryForList(cte +
                "SELECT (completed_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS day, " +
                "ROUND(AVG(normalized_score), 2) AS avg_score, COUNT(*)::bigint AS attempts " +
                "FROM facts" + where + " GROUP BY 1 ORDER BY 1 ASC", args.toArray());
        var scoreTrend = new ArrayList<Map<String, Object>>(trendRows.size());
        for (var tr : trendRows) {
            BigDecimal avg = decimal(tr.get("avg_score"));
            scoreTrend.add(Map.of(
                    "date", String.valueOf(tr.get("day")),
                    "score", avg != null ? avg : BigDecimal.ZERO,
                    "averageScore", avg != null ? avg : BigDecimal.ZERO,
                    "attempts", ((Number) tr.get("attempts")).longValue()
            ));
        }

        var recentRows = jdbc.queryForList(cte +
                "SELECT * FROM facts" + where + " ORDER BY completed_at DESC LIMIT 5", args.toArray());
        var recentResults = new ArrayList<Map<String, Object>>(recentRows.size());
        for (var r : recentRows) {
            UUID id = (UUID) r.get("result_id");
            String lc = String.valueOf(r.get("license_class"));
            var rr = new LinkedHashMap<String, Object>();
            rr.put("resultId", id);
            rr.put("title", r.get("display_title"));
            rr.put("activityType", r.get("activity_type"));
            rr.put("licenseClass", lc);
            rr.put("result", r.get("result"));
            rr.put("score", decimal(r.get("normalized_score")));
            rr.put("maxScore", 100);
            rr.put("sourceScore", decimal(r.get("source_score")));
            rr.put("sourceMaxScore", decimal(r.get("source_max_score")));
            rr.put("correctCount", ((Number) r.get("correct_count")).intValue());
            rr.put("questionCount", ((Number) r.get("question_count")).intValue());
            rr.put("completedAt", instant(r.get("completed_at")));
            rr.put("resultAvailable", true);
            rr.put("reviewAvailable", true);
            rr.put("reasonCode", null);
            rr.put("sourceResult", sourceResultMap("PRACTICE_SESSION", id, lc));
            recentResults.add(rr);
        }

        var out = new LinkedHashMap<String, Object>();
        out.put("licenseClass", license);
        out.put("period", window.period());
        out.put("timezone", ResultScopeHelper.ZONE.toString());
        out.put("asOf", window.asOf());
        out.put("from", window.from());
        out.put("to", window.to());
        out.put("dataStatus", "READY");
        out.put("trendMode", "DAILY");
        out.put("scoreTrendTruncated", false);
        out.put("scoreTrendTotalDays", scoreTrend.size());
        out.put("scoreTrendLimit", 3660);
        out.put("summary", summary);
        out.put("scoreTrend", scoreTrend);
        out.put("recentResults", recentResults);
        return out;
    }

    public Map<String, Object> getCombinedAnalytics(UUID userId, String licenseClass, String period, Instant requestedAsOf) {
        String license = ResultScopeHelper.requireLicense(licenseClass);
        Instant now = requestedAsOf != null ? requestedAsOf : Instant.now();
        ResultScopeHelper.Window window = ResultScopeHelper.analyticsWindow(period, now);

        var args = new ArrayList<Object>();
        args.add(userId);
        args.add(userId);
        StringBuilder where = new StringBuilder(" WHERE license_class = ?");
        args.add(license);
        if (window.from() != null) {
            where.append(" AND completed_at >= ?");
            args.add(ts(window.from()));
        }
        where.append(" AND completed_at <= ?");
        args.add(ts(window.to()));

        String cte = "WITH facts AS (" + THEORY_FACTS_SQL + " UNION ALL " + SIMULATION_FACTS_SQL + ") ";
        var sumRow = jdbc.queryForMap(cte +
                "SELECT COUNT(*)::bigint AS attempts, " +
                "ROUND(AVG(normalized_score), 2) AS avg_score, " +
                "ROUND(100.0 * COUNT(*) FILTER (WHERE result = 'PASSED') / NULLIF(COUNT(*), 0), 2) AS pass_rate, " +
                "COUNT(*) FILTER (WHERE module = 'THEORY')::bigint AS theory_attempts, " +
                "COUNT(*) FILTER (WHERE module = 'SIMULATION')::bigint AS sim_attempts " +
                "FROM facts" + where, args.toArray());

        var summary = new LinkedHashMap<String, Object>();
        summary.put("averageScore", decimal(sumRow.get("avg_score")));
        summary.put("maxScore", 100);
        summary.put("scoreBasis", "NORMALIZED_PERCENT_100");
        summary.put("passRate", decimal(sumRow.get("pass_rate")));
        summary.put("totalExp", 0L);
        summary.put("attempts", ((Number) sumRow.get("attempts")).longValue());
        summary.put("theoryAttempts", ((Number) sumRow.get("theory_attempts")).longValue());
        summary.put("simulationAttempts", ((Number) sumRow.get("sim_attempts")).longValue());
        summary.put("theoryExp", 0L);
        summary.put("simulationExp", 0L);

        var trendRows = jdbc.queryForList(cte +
                "SELECT (completed_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS day, " +
                "ROUND(AVG(normalized_score), 2) AS avg_score, COUNT(*)::bigint AS attempts " +
                "FROM facts" + where + " GROUP BY 1 ORDER BY 1 ASC", args.toArray());
        var scoreTrend = new ArrayList<Map<String, Object>>(trendRows.size());
        for (var tr : trendRows) {
            BigDecimal avg = decimal(tr.get("avg_score"));
            scoreTrend.add(Map.of(
                    "date", String.valueOf(tr.get("day")),
                    "averageScore", avg != null ? avg : BigDecimal.ZERO,
                    "score", avg != null ? avg : BigDecimal.ZERO,
                    "attempts", ((Number) tr.get("attempts")).longValue()
            ));
        }

        var recentRows = jdbc.queryForList(cte +
                "SELECT * FROM facts" + where + " ORDER BY completed_at DESC, source_type, source_id DESC LIMIT 5", args.toArray());
        var recentResults = new ArrayList<Map<String, Object>>(recentRows.size());
        for (var r : recentRows) {
            UUID id = (UUID) r.get("result_id");
            String sourceType = String.valueOf(r.get("source_type"));
            var rr = new LinkedHashMap<String, Object>();
            rr.put("module", r.get("module"));
            rr.put("resultId", id);
            rr.put("sourceType", sourceType);
            rr.put("sourceId", id);
            rr.put("activityType", r.get("activity_type"));
            rr.put("displayTitle", r.get("display_title"));
            rr.put("licenseClass", license);
            rr.put("sourceScore", decimal(r.get("source_score")));
            rr.put("sourceMaxScore", decimal(r.get("source_max_score")));
            rr.put("normalizedScore", decimal(r.get("normalized_score")));
            rr.put("result", r.get("result"));
            rr.put("completedAt", instant(r.get("completed_at")));
            rr.put("resultAvailable", true);
            rr.put("reviewAvailable", true);
            rr.put("presetSetId", r.get("preset_set_id"));
            rr.put("presetVersionId", r.get("preset_version_id"));
            rr.put("sourceResult", sourceResultMap(sourceType, id, license));
            recentResults.add(rr);
        }

        var out = new LinkedHashMap<String, Object>();
        out.put("performanceMode", "COMBINED");
        out.put("licenseClass", license);
        out.put("period", window.period());
        out.put("timezone", ResultScopeHelper.ZONE.toString());
        out.put("from", window.from());
        out.put("to", window.to());
        out.put("asOf", window.asOf());
        out.put("ruleVersion", "DIRECT_PRACTICE_V1");
        out.put("scoreBasis", "NORMALIZED_PERCENT_100");
        out.put("partial", false);
        out.put("dataStatus", "READY");
        out.put("simulationReady", true);
        out.put("sourceWatermark", 1L);
        out.put("syncStatus", ResultScopeHelper.readySyncStatus(window.asOf()));
        out.put("expScope", ResultScopeHelper.expScopeStub(license, window));
        out.put("summary", summary);
        out.put("scoreTrendTruncated", false);
        out.put("scoreTrendTotalDays", scoreTrend.size());
        out.put("scoreTrendLimit", 3660);
        out.put("scoreTrend", scoreTrend);
        out.put("recentResults", recentResults);
        return out;
    }

    public Map<String, Object> getSimulationHistory(
            UUID userId,
            String licenseClass,
            String activityType,
            String result,
            Instant from,
            Instant to,
            int page,
            int size,
            String sort,
            Instant requestedAsOf) {
        String license = ResultScopeHelper.requireLicense(licenseClass);
        Instant asOf = requestedAsOf != null ? requestedAsOf : Instant.now();
        if (activityType != null && !Set.of("SIM_RANDOM_EXAM", "SIM_PRESET_EXAM").contains(activityType)) {
            throw ResultScopeHelper.invalid("Invalid simulation activityType");
        }
        if (result != null && !Set.of("PASSED", "FAILED").contains(result)) {
            throw ResultScopeHelper.invalid("Invalid result");
        }
        String resolvedSort = (sort == null || sort.isBlank()) ? "completedAt,desc" : sort;
        if (!Set.of("completedAt,desc", "completedAt,asc").contains(resolvedSort)) {
            throw ResultScopeHelper.invalid("Use completedAt,desc or completedAt,asc");
        }

        var args = new ArrayList<Object>();
        args.add(userId);
        StringBuilder where = new StringBuilder(" WHERE license_class = ?");
        args.add(license);
        if (activityType != null) {
            where.append(" AND activity_type = ?");
            args.add(activityType);
        }
        if (result != null) {
            where.append(" AND result = ?");
            args.add(result);
        }
        if (from != null) {
            where.append(" AND completed_at >= ?");
            args.add(ts(from));
        }
        if (to != null) {
            where.append(" AND completed_at <= ?");
            args.add(ts(to));
        }

        String cte = "WITH facts AS (" + SIMULATION_FACTS_SQL + ") ";
        Long total = jdbc.queryForObject(cte + "SELECT COUNT(*) FROM facts" + where, Long.class, args.toArray());
        long totalElements = total != null ? total : 0L;

        String dir = resolvedSort.endsWith("asc") ? "ASC" : "DESC";
        var queryArgs = new ArrayList<Object>(args);
        queryArgs.add(size);
        queryArgs.add((long) page * size);
        var rows = jdbc.queryForList(
                cte + "SELECT * FROM facts" + where + " ORDER BY completed_at " + dir + ", source_id " + dir + " LIMIT ? OFFSET ?",
                queryArgs.toArray()
        );

        var content = new ArrayList<Map<String, Object>>(rows.size());
        for (var r : rows) {
            UUID id = (UUID) r.get("source_id");
            int scoreVal = ((Number) r.get("source_score")).intValue();
            var item = new LinkedHashMap<String, Object>();
            item.put("resultId", id);
            item.put("sessionId", id);
            item.put("sourceType", "SIMULATION_SESSION");
            item.put("sourceId", id);
            item.put("module", "SIMULATION");
            item.put("activityType", r.get("activity_type"));
            item.put("displayTitle", r.get("display_title"));
            item.put("licenseClass", license);
            item.put("score", scoreVal);
            item.put("maxScore", 50);
            item.put("sourceScore", scoreVal);
            item.put("sourceMaxScore", 50);
            item.put("result", r.get("result"));
            item.put("startedAt", instant(r.get("started_at")));
            item.put("completedAt", instant(r.get("completed_at")));
            item.put("durationSeconds", r.get("duration_seconds") != null ? ((Number) r.get("duration_seconds")).intValue() : null);
            item.put("bankVersion", r.get("bank_version") != null ? r.get("bank_version") : "latest");
            item.put("scoringVersion", r.get("scoring_version") != null ? r.get("scoring_version") : "SIM_V1");
            item.put("presetSetId", r.get("preset_set_id"));
            item.put("presetVersionId", r.get("preset_version_id"));
            item.put("resultAvailable", true);
            item.put("reviewAvailable", true);
            item.put("sourceResult", sourceResultMap("SIMULATION_SESSION", id, license));
            content.add(item);
        }

        int totalPages = totalElements == 0 ? 0 : (int) ((totalElements + size - 1) / size);
        var out = new LinkedHashMap<String, Object>();
        out.put("performanceMode", "COMBINED");
        out.put("licenseClass", license);
        out.put("module", "SIMULATION");
        out.put("asOf", asOf);
        out.put("page", page);
        out.put("size", size);
        out.put("sort", resolvedSort);
        out.put("totalElements", totalElements);
        out.put("totalPages", totalPages);
        out.put("content", content);
        out.put("dataStatus", "READY");
        out.put("simulationReady", true);
        out.put("sourceWatermark", 1L);
        out.put("syncStatus", ResultScopeHelper.readySyncStatus(asOf));
        return out;
    }

    private Map<String, Object> toHistoryItem(Map<String, Object> r) {
        UUID id = (UUID) r.get("result_id");
        String sourceType = String.valueOf(r.get("source_type"));
        String licenseClass = String.valueOf(r.get("license_class"));
        var item = new LinkedHashMap<String, Object>();
        item.put("id", id);
        item.put("sourceType", sourceType);
        item.put("sourceId", id);
        item.put("activityType", r.get("activity_type"));
        item.put("displayTitle", r.get("display_title"));
        item.put("licenseClass", licenseClass);
        item.put("correctCount", r.get("correct_count") != null ? ((Number) r.get("correct_count")).intValue() : null);
        item.put("questionCount", r.get("question_count") != null ? ((Number) r.get("question_count")).intValue() : null);
        item.put("resultAvailable", true);
        item.put("reviewAvailable", true);
        item.put("reasonCode", null);
        item.put("sourceResult", sourceResultMap(sourceType, id, licenseClass));
        item.put("targetType", "EXAM");
        item.put("targetId", r.get("target_id") != null ? r.get("target_id") : id);
        item.put("attemptNo", 1);
        item.put("result", r.get("result"));
        item.put("score", decimal(r.get("source_score")));
        item.put("maxScore", decimal(r.get("source_max_score")));
        item.put("progress", BigDecimal.valueOf(100));
        item.put("durationSeconds", r.get("duration_seconds") != null ? ((Number) r.get("duration_seconds")).intValue() : null);
        item.put("startedAt", instant(r.get("started_at")));
        item.put("completedAt", instant(r.get("completed_at")));
        return item;
    }
}
