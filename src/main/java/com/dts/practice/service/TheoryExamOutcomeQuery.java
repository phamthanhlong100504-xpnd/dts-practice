package com.dts.practice.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Shared by history, analytics and replay. The outer exams table must be aliased e. */
@Repository
public class TheoryExamOutcomeQuery {
    public static final String PASSED_SQL = buildPassedSql();

    private final JdbcTemplate jdbc;

    public TheoryExamOutcomeQuery(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static String buildPassedSql() {
        // Only the fixed, validated catalog from ExamMatrix is interpolated here.
        String bank = TheoryBankScoringPolicy.MODERN_BANK;
        String thresholds = ExamMatrix.supportedClasses().stream()
                .map(license -> "WHEN '" + license + "' THEN "
                        + TheoryBankScoringPolicy.requiredCorrect(bank, license))
                .collect(Collectors.joining(" "));

        // Match ExamService.hasWrongCritical: modern sessions store the critical
        // question on the exam, legacy sessions use the question's global flag.
        return """
                (CASE WHEN e.bank_version = '%s' THEN
                    e.correct_count >= (CASE e.exam_type %s END)
                    AND NOT EXISTS (
                        SELECT 1 FROM exam_answers ea
                        WHERE ea.exam_id = e.id AND ea.question_id = e.critical_question_id
                          AND ea.is_correct IS NOT TRUE
                    )
                ELSE
                    e.correct_count >= %d AND NOT EXISTS (
                        SELECT 1 FROM exam_answers ea JOIN questions q ON q.id = ea.question_id
                        WHERE ea.exam_id = e.id AND q.is_critical AND ea.is_correct IS NOT TRUE
                    )
                END)
                """.formatted(bank, thresholds, TheoryBankScoringPolicy.LEGACY_REQUIRED_CORRECT);
    }

    public Map<UUID, Boolean> forExams(List<UUID> ids) {
        if (ids.isEmpty()) return Map.of();
        Map<UUID, Boolean> results = new HashMap<>();
        String sql = "SELECT e.id, " + PASSED_SQL + " AS passed FROM exams e WHERE e.id = ANY (?)";
        jdbc.query(sql, rs -> {
            results.put(rs.getObject("id", UUID.class), rs.getObject("passed", Boolean.class));
        }, (Object) ids.toArray(UUID[]::new));
        return results;
    }
}
