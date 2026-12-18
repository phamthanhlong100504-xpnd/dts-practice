package com.dts.practice.service;

import com.dts.practice.service.TheoryProgressEvent.Scope;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read only the authenticated learner's recent snapshots. No cross-database SQL. */
@Service
public class TheoryProgressRecovery {
    private final NamedParameterJdbcTemplate jdbc;
    private final Instant since;

    // Ignore records from earlier releases. Set theory.recovery.since to the UTC
    // deployment instant for a stricter cutover. The rolling 24-hour bound always applies.
    public TheoryProgressRecovery(NamedParameterJdbcTemplate jdbc,
            @Value("${theory.recovery.since:2026-12-18T06:55:21Z}") String since) {
        this.jdbc = jdbc;
        this.since = Instant.parse(since);
    }

    private static final String RECENT = """
            WITH exams_recent AS (
                SELECT e.id, e.mode, e.critical_question_id, e.completed_at, e.status
                FROM exams e
                WHERE e.user_id = :uid AND e.exam_type = :lic AND e.bank_version = :bank
                  AND ((e.mode = 'EXAM' AND e.status IN ('COMPLETED','TIMEOUT') AND e.completed_at >= :cut)
                    OR (e.mode = 'PRACTICE' AND (e.updated_at >= :cut OR e.status IN ('IN_PROGRESS','PAUSED'))))
            ), sessions AS (
                SELECT 'CRITICAL' AS dim, answers FROM critical_question_sessions
                WHERE user_id = :uid AND license_class = :lic AND bank_version = :bank
                  AND (updated_at >= :cut OR status = 'IN_PROGRESS')
                UNION ALL
                SELECT 'REVIEW', answers FROM wrong_question_review_sessions
                WHERE user_id = :uid AND license_class = :lic AND bank_version = :bank
                  AND (completed_at >= :cut OR status = 'IN_PROGRESS')
            ), items AS (
                SELECT CASE WHEN e.mode = 'EXAM' THEN 'EXAM' ELSE 'REVIEW' END AS dim,
                       e.id AS exam_id, a.question_id AS qid, a.selected_answer AS answer,
                       a.is_correct AS correct, e.critical_question_id = a.question_id AS pinned,
                       (a.question_snapshot ->> 'chapter')::integer AS chapter,
                       CASE WHEN e.mode = 'EXAM' THEN e.completed_at ELSE a.answered_at END AS at_time
                FROM exams_recent e JOIN exam_answers a ON a.exam_id = e.id
                WHERE (e.mode = 'PRACTICE' AND a.answered_at >= :cut
                       OR e.mode = 'EXAM' AND a.is_correct IS FALSE)
                UNION ALL
                SELECT s.dim, NULL::uuid, x.key::integer, x.value->>'selectedAnswer',
                       (x.value->>'isCorrect')::boolean, NULL::boolean, NULL::integer,
                       (x.value->>'answeredAt')::timestamptz
                FROM sessions s CROSS JOIN LATERAL jsonb_each(s.answers) x
            )
            SELECT i.*, COALESCE(i.chapter,q.chapter) AS chapter_id,
                   CASE WHEN i.exam_id IS NOT NULL THEN COALESCE(i.pinned,false)
                        WHEN i.dim='CRITICAL' THEN true
                        ELSE q.is_critical AND jsonb_exists(q.critical_licenses,:lic) END AS critical
            FROM items i LEFT JOIN questions q ON q.id=i.qid AND q.bank_version=:bank
            WHERE i.at_time >= :cut AND i.at_time <= :until AND i.correct IS NOT NULL
              AND COALESCE(i.chapter,q.chapter)>0 AND length(btrim(i.answer)) BETWEEN 1 AND 10
            ORDER BY i.at_time DESC, i.qid, i.dim LIMIT 1200
            """;

    public List<TheoryProgressEvent> recent(Scope scope, Instant now) {
        if (!TheoryBankScoringPolicy.usesModernExamMatrix(scope.bank())) return List.of();
        Instant cut = now.minus(24, ChronoUnit.HOURS);
        if (cut.isBefore(since)) cut = since;
        if (cut.isAfter(now)) return List.of();
        return jdbc.query(RECENT, Map.of("uid", scope.userId(), "lic", scope.license(),
                "bank", scope.bank(), "cut", cut.atOffset(ZoneOffset.UTC), "until", now.atOffset(ZoneOffset.UTC)),
                (rs, n) -> {
                    int id = rs.getInt("qid");
                    int chapter = rs.getInt("chapter_id");
                    boolean critical = rs.getBoolean("critical");
                    Instant at = rs.getObject("at_time", OffsetDateTime.class).toInstant();
                    String answer = rs.getString("answer");
                    String dim = rs.getString("dim");
                    if ("EXAM".equals(dim)) {
                        return TheoryProgressEvent.examMiss(scope, rs.getObject("exam_id", UUID.class),
                                id, chapter, critical, at, answer);
                    }
                    boolean correct = rs.getBoolean("correct");
                    boolean criticalStudy = "CRITICAL".equals(dim);
                    return TheoryProgressEvent.study(scope, id, chapter, critical, dim,
                            criticalStudy ? true : null, criticalStudy && correct ? null : !correct,
                            at, answer, correct);
                });
    }
}
