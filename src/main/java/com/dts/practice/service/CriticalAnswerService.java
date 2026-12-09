package com.dts.practice.service;

import com.dts.practice.dto.request.SubmitCriticalAnswerRequest;
import com.dts.practice.dto.response.CriticalAnswerResponse;
import com.dts.practice.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.dts.practice.service.ReviewSessionJsonSupport.StoredAnswer;

@Service
@RequiredArgsConstructor
public class CriticalAnswerService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final com.dts.practice.client.ProgressSyncClient progressSyncClient;

    @Transactional
    public CriticalAnswerResponse submitAnswer(
            UUID userId,
            SubmitCriticalAnswerRequest request
    ) {
        String license = normalizeLicense(request.licenseClass());
        String answer = request.selectedAnswer()
                .trim()
                .toUpperCase(Locale.ROOT);

        // Khóa phiên để answer và việc kết thúc phiên không ghi đè nhau.
        List<Session> sessions = jdbcTemplate.query("""
                SELECT license_class, bank_version, status,
                       initial_learned_ids::text AS initial_learned_ids_json,
                       answers::text AS answers_json
                FROM critical_question_sessions
                WHERE id = ? AND user_id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new Session(
                        rs.getString("license_class"),
                        rs.getString("bank_version"),
                        rs.getString("status"),
                        rs.getString("initial_learned_ids_json"),
                        rs.getString("answers_json")
                ),
                request.sessionId(),
                userId
        );

        if (sessions.size() != 1) {
            throw BusinessException.notFound(
                    "Critical-question session not found"
            );
        }

        Session session = sessions.get(0);

        if (!license.equals(session.licenseClass())) {
            throw BusinessException.badRequest(
                    "License class does not match the session"
            );
        }

        if (!CurrentQuestionBank.currentVersion().equals(session.bankVersion())) {
            throw BusinessException.conflict(
                    "Question bank version changed"
            );
        }

        if ("SUPERSEDED".equals(session.status())) {
            throw BusinessException.conflict(
                    "Critical-question session was superseded"
            );
        }

        List<QuestionCheck> questions = jdbcTemplate.query("""
                SELECT q.chapter,
                       q.correct_answer,
                       q.explanation,
                       EXISTS (
                           SELECT 1
                           FROM jsonb_array_elements(q.options) option
                           WHERE upper(btrim(option->>'label')) = ?
                       ) AS valid_option
                FROM questions q
                WHERE q.id = ?
                  AND q.bank_version = ?
                  AND q.is_active = TRUE
                  AND q.is_critical = TRUE
                  AND jsonb_exists(q.critical_licenses, ?)
                  AND jsonb_exists(q.applicable_licenses, ?)
                """,
                (rs, rowNum) -> new QuestionCheck(
                        rs.getInt("chapter"),
                        rs.getString("correct_answer"),
                        rs.getString("explanation"),
                        rs.getBoolean("valid_option")
                ),
                answer,
                request.questionId(),
                CurrentQuestionBank.currentVersion(),
                license,
                license
        );

        if (questions.size() != 1) {
            throw BusinessException.badRequest(
                    "Question is not a critical question in this session"
            );
        }

        QuestionCheck question = questions.get(0);

        if (!question.validOption()) {
            throw BusinessException.of(
                    "INVALID_ANSWER_OPTION",
                    "Answer option does not belong to this question",
                    HttpStatus.BAD_REQUEST
            );
        }

        Map<Integer, StoredAnswer> answersMap =
                ReviewSessionJsonSupport.parseAnswers(objectMapper, session.answersJson());
        StoredAnswer previous = answersMap.get(request.questionId());

        // Gửi lại cùng đáp án giữ nguyên thời điểm đã lưu, kể cả sau
        // khi phiên COMPLETED. SUPERSEDED đã bị chặn ở phía trên.
        if (previous != null && previous.selectedAnswer().equals(answer)) {
            return new CriticalAnswerResponse(
                    request.questionId(),
                    answer,
                    previous.isCorrect(),
                    question.correctAnswer(),
                    question.explanation(),
                    previous.answeredAt()
            );
        }

        if (!"IN_PROGRESS".equals(session.status())) {
            throw BusinessException.conflict(
                    "Critical-question session is completed"
            );
        }

        boolean correct =
                answer.equalsIgnoreCase(question.correctAnswer());

        Timestamp savedAt = jdbcTemplate.queryForObject("SELECT clock_timestamp()", Timestamp.class);
        Instant answeredAt = savedAt != null ? savedAt.toInstant() : Instant.now();

        answersMap.put(
                request.questionId(),
                new StoredAnswer(answer, correct, answeredAt)
        );

        jdbcTemplate.update("""
                UPDATE critical_question_sessions
                SET answers = ?::jsonb,
                    updated_at = NOW()
                WHERE id = ? AND user_id = ?
                """,
                ReviewSessionJsonSupport.writeAnswers(objectMapper, answersMap),
                request.sessionId(),
                userId
        );

        // Sync critical question progress to dts-progress:
        // - learned = true for any answered critical question (correct or wrong)
        // - needsReview = true only when wrong; when right, keep existing wrong-review flag untouched
        progressSyncClient.syncQuestionProgress(
                userId,
                license,
                CurrentQuestionBank.currentVersion(),
                request.questionId(),
                question.chapter(),
                true,
                "CRITICAL",
                true,
                correct ? null : Boolean.TRUE,
                answeredAt,
                answer,
                correct
        );

        Set<Integer> initialLearnedIds =
                ReviewSessionJsonSupport.parseIdSet(objectMapper, session.initialLearnedIdsJson());

        List<Integer> allCriticalIds = jdbcTemplate.queryForList("""
                SELECT q.id
                FROM questions q
                WHERE q.bank_version = ?
                  AND q.is_active = TRUE
                  AND q.is_critical = TRUE
                  AND jsonb_exists(q.critical_licenses, ?)
                """,
                Integer.class,
                CurrentQuestionBank.currentVersion(),
                license
        );

        long unanswered = allCriticalIds.stream()
                .filter(id -> !initialLearnedIds.contains(id) && !answersMap.containsKey(id))
                .count();

        if (unanswered == 0) {
            jdbcTemplate.update("""
                    UPDATE critical_question_sessions
                    SET status = 'COMPLETED',
                        completed_at = ?,
                        updated_at = NOW()
                    WHERE id = ?
                      AND user_id = ?
                      AND status = 'IN_PROGRESS'
                    """,
                    Timestamp.from(answeredAt),
                    request.sessionId(),
                    userId
            );
        }

        return new CriticalAnswerResponse(
                request.questionId(),
                answer,
                correct,
                question.correctAnswer(),
                question.explanation(),
                answeredAt
        );
    }

    private static String normalizeLicense(String value) {
        if (value == null || value.isBlank()) {
            throw BusinessException.badRequest(
                    "License class is required"
            );
        }

        String license =
                value.trim().toUpperCase(Locale.ROOT);

        ExamMatrix.forClass(license);
        return license;
    }

    private record Session(
            String licenseClass,
            String bankVersion,
            String status,
            String initialLearnedIdsJson,
            String answersJson
    ) {}

    private record QuestionCheck(
            int chapter,
            String correctAnswer,
            String explanation,
            boolean validOption
    ) {}
}