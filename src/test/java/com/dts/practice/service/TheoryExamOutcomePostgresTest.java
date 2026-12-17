package com.dts.practice.service;

import com.dts.practice.result.ResultAdminService;
import com.dts.practice.result.ResultReadService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Testcontainers(disabledWithoutDocker = true)
class TheoryExamOutcomePostgresTest {
    @Container
    static final PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:15-alpine");

    private final UUID user = UUID.randomUUID();
    private final Map<UUID, Boolean> expected = new HashMap<>();
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()));
        jdbc.execute("CREATE TABLE IF NOT EXISTS preset_exam_sets (id uuid PRIMARY KEY, title text)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS questions (id int PRIMARY KEY, is_critical boolean)");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS exams (
                    id uuid PRIMARY KEY, user_id uuid, exam_type text, bank_version text, mode text,
                    status text, total_questions int, correct_count int, critical_question_id int,
                    started_at timestamptz DEFAULT now(), completed_at timestamptz DEFAULT now(),
                    preset_exam_set_id uuid)
                """);
        jdbc.execute("CREATE TABLE IF NOT EXISTS exam_answers (exam_id uuid, question_id int, is_correct boolean)");
        jdbc.update("INSERT INTO questions VALUES (1, false), (2, true) ON CONFLICT DO NOTHING");
    }

    @Test
    void historyAndReplayAgreeOnEveryLicenseAndCriticalAnswers() {
        for (String license : ExamMatrix.supportedClasses()) {
            var rule = ExamMatrix.forClass(license);
            int min = rule.requiredCorrect();
            modern(license, min, true, true);
            modern(license, min - 1, true, false);
            modern(license, rule.totalQuestions() - 1, false, false);
            modern(license, rule.totalQuestions() - 1, null, false);
        }
        modern("B1", 22, true, false);
        modern("B1", 23, true, true);
        modern("B1", 24, true, true);
        modern("B1", 25, true, true);
        modern("B", 26, true, false);
        assertHistoryAndReplay();

        var admin = new ResultAdminService(jdbc);
        Instant now = Instant.now().plusSeconds(2);
        var scope = admin.parseScope(null, null, "B1", "THEORY", "ALL", now);
        var summary = (Map<?, ?>) admin.overview(scope, now).get("summary");
        assertEquals(4L, summary.get("passedAttempts"));
        assertEquals(4L, summary.get("failedAttempts"));
    }

    @Test
    void legacyUsesItsOwnThresholdAndFlagsAndPracticeStaysOutOfHistory() {
        add("B", "legacy-v1", 25, 21, null, true, true);
        add("B", "legacy-v1", 25, 20, null, true, false);
        add("B", "legacy-v1", 25, 24, null, false, false);
        UUID practice = modern("B1", 23, true, true);
        jdbc.update("UPDATE exams SET mode = 'PRACTICE' WHERE id = ?", practice);
        assertHistoryAndReplay();
    }

    private UUID modern(String license, int correct, Boolean criticalAnswer, boolean pass) {
        // Global flags must not override the critical question selected for this session.
        return add(license, "dts-2026-600-v1", ExamMatrix.forClass(license).totalQuestions(),
                correct, 1, criticalAnswer, pass);
    }

    private UUID add(String license, String bank, int total, int correct,
                     Integer criticalId, Boolean criticalAnswer, boolean pass) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO exams (id, user_id, exam_type, bank_version, mode, status,
                                   total_questions, correct_count, critical_question_id)
                VALUES (?, ?, ?, ?, 'EXAM', ?, ?, ?, ?)
                """, id, user, license, bank, criticalAnswer == null ? "TIMEOUT" : "COMPLETED",
                total, correct, criticalId);
        Boolean first = criticalId == null ? Boolean.TRUE : criticalAnswer;
        Boolean second = criticalId == null ? criticalAnswer : Boolean.valueOf(correct == total);
        jdbc.update("INSERT INTO exam_answers VALUES (?, 1, ?), (?, 2, ?)", id, first, id, second);
        expected.put(id, pass);
        return id;
    }

    private void assertHistoryAndReplay() {
        assertEquals(expected, new TheoryExamOutcomeQuery(jdbc).forExams(List.copyOf(expected.keySet())));
        var history = new ResultReadService(jdbc).getHistory(user, "EXAM", null, null, null,
                null, null, null, 0, 100, "DESC");
        Map<UUID, Boolean> actual = new HashMap<>();
        for (Object item : (List<?>) history.get("content")) {
            var row = (Map<?, ?>) item;
            actual.put((UUID) row.get("id"), "PASSED".equals(row.get("result")));
        }
        Map<UUID, Boolean> visible = new HashMap<>(expected);
        jdbc.queryForList("SELECT id FROM exams WHERE mode = 'PRACTICE' AND user_id = ?", UUID.class, user)
                .forEach(visible::remove);
        assertEquals(visible, actual);
    }
}
