package com.dts.practice.service;

import com.dts.practice.dto.response.WrongReviewAnswerResponse;
import com.dts.practice.dto.response.WrongReviewSessionResponse;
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
import java.util.UUID;

import static com.dts.practice.service.ReviewSessionJsonSupport.StoredAnswer;

@Service
@RequiredArgsConstructor
public class WrongReviewInteractionService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final WrongQuestionProgressService wrongQuestionProgressService;
    private final WrongReviewSessionService wrongReviewSessionService;

    @Transactional
    public WrongReviewAnswerResponse submitAnswer(
            UUID sessionId,
            UUID userId,
            Integer questionId,
            String selectedAnswer
    ) {
        Session session = lockSession(sessionId, userId);
        requireInProgress(session);

        if (questionId == null
                || selectedAnswer == null
                || selectedAnswer.isBlank()) {
            throw BusinessException.badRequest(
                    "Question and selected answer are required"
            );
        }

        List<Integer> questionIds =
                ReviewSessionJsonSupport.parseIdList(objectMapper, session.questionIdsJson());
        if (!questionIds.contains(questionId)) {
            throw BusinessException.badRequest(
                    "Question is not in this review session"
            );
        }

        String answer = selectedAnswer
                .trim()
                .toUpperCase(Locale.ROOT);

        List<QuestionCheck> questions = jdbcTemplate.query("""
                SELECT q.correct_answer,
                       q.explanation,
                       EXISTS (
                           SELECT 1
                           FROM jsonb_array_elements(q.options) option
                           WHERE upper(btrim(option->>'label')) = ?
                       ) AS valid_option
                FROM questions q
                WHERE q.id = ?
                  AND q.bank_version = ?
                  AND jsonb_exists(
                      q.applicable_licenses,
                      ?
                  )
                """,
                (rs, rowNum) -> new QuestionCheck(
                        rs.getString("correct_answer"),
                        rs.getString("explanation"),
                        rs.getBoolean("valid_option")
                ),
                answer,
                questionId,
                session.bankVersion(),
                session.licenseClass()
        );

        if (questions.size() != 1) {
            throw BusinessException.badRequest(
                    "Question is not in this review session"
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

        Map<Integer, StoredAnswer> storedAnswers =
                ReviewSessionJsonSupport.parseAnswers(objectMapper, session.answersJson());
        StoredAnswer saved = storedAnswers.get(questionId);

        // Request gửi lại cùng đáp án không ghi lại progress hoặc answered_at.
        if (saved != null && saved.selectedAnswer().equals(answer)) {
            return new WrongReviewAnswerResponse(
                    questionId,
                    saved.selectedAnswer(),
                    saved.isCorrect(),
                    question.correctAnswer(),
                    question.explanation(),
                    saved.answeredAt()
            );
        }

        boolean correct = answer.equalsIgnoreCase(
                question.correctAnswer()
        );

        Timestamp storedTime = jdbcTemplate.queryForObject("SELECT clock_timestamp()", Timestamp.class);
        Instant answeredAt = storedTime != null ? storedTime.toInstant() : Instant.now();

        storedAnswers.put(questionId, new StoredAnswer(answer, correct, answeredAt));

        jdbcTemplate.update("""
                UPDATE wrong_question_review_sessions
                SET answers = ?::jsonb
                WHERE id = ?
                  AND user_id = ?
                  AND status = 'IN_PROGRESS'
                """,
                ReviewSessionJsonSupport.writeAnswers(objectMapper, storedAnswers),
                sessionId,
                userId
        );

        // Chỉ gửi kết quả sang Progress sau khi lưu thành công đáp án của phiên.
        wrongQuestionProgressService.recordAnswer(
                userId,
                session.licenseClass(),
                session.bankVersion(),
                questionId,
                answer,
                answeredAt
        );

        return new WrongReviewAnswerResponse(
                questionId,
                answer,
                correct,
                question.correctAnswer(),
                question.explanation(),
                answeredAt
        );
    }

    @Transactional
    public WrongReviewSessionResponse saveCursor(
            UUID sessionId,
            UUID userId,
            Integer questionId
    ) {
        Session session = lockSession(sessionId, userId);
        requireInProgress(session);

        if (questionId == null) {
            throw BusinessException.badRequest(
                    "Question ID is required"
            );
        }

        List<Integer> questionIds =
                ReviewSessionJsonSupport.parseIdList(objectMapper, session.questionIdsJson());
        if (!questionIds.contains(questionId)) {
            throw BusinessException.badRequest(
                    "Question is not in this review session"
            );
        }

        List<Integer> matched = jdbcTemplate.query("""
                SELECT q.id
                FROM questions q
                WHERE q.id = ?
                  AND q.bank_version = ?
                  AND jsonb_exists(
                      q.applicable_licenses,
                      ?
                  )
                """,
                (rs, rowNum) -> rs.getInt("id"),
                questionId,
                session.bankVersion(),
                session.licenseClass()
        );

        if (matched.size() != 1) {
            throw BusinessException.badRequest(
                    "Question is not in this review session"
            );
        }

        if (!questionId.equals(session.currentQuestionId())) {
            jdbcTemplate.update("""
                    UPDATE wrong_question_review_sessions
                    SET current_question_id = ?
                    WHERE id = ?
                      AND user_id = ?
                      AND status = 'IN_PROGRESS'
                    """,
                    questionId,
                    sessionId,
                    userId
            );
        }

        return wrongReviewSessionService.get(
                sessionId,
                userId
        );
    }

    private Session lockSession(
            UUID sessionId,
            UUID userId
    ) {
        List<Session> sessions = jdbcTemplate.query("""
                SELECT license_class,
                       bank_version,
                       status,
                       current_question_id,
                       question_ids::text AS question_ids_json,
                       answers::text AS answers_json
                FROM wrong_question_review_sessions
                WHERE id = ?
                  AND user_id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new Session(
                        rs.getString("license_class"),
                        rs.getString("bank_version"),
                        rs.getString("status"),
                        rs.getInt("current_question_id"),
                        rs.getString("question_ids_json"),
                        rs.getString("answers_json")
                ),
                sessionId,
                userId
        );

        if (sessions.size() != 1) {
            throw BusinessException.notFound(
                    "Wrong-question review session not found"
            );
        }

        Session session = sessions.get(0);

        if (!CurrentQuestionBank.currentVersion().equals(session.bankVersion())) {
            throw BusinessException.conflict(
                    "Question bank version changed; start a new review"
            );
        }

        return session;
    }

    private static void requireInProgress(Session session) {
        if (!"IN_PROGRESS".equals(session.status())) {
            throw BusinessException.conflict(
                    "Review session is already completed"
            );
        }
    }

    private record Session(
            String licenseClass,
            String bankVersion,
            String status,
            Integer currentQuestionId,
            String questionIdsJson,
            String answersJson
    ) {}

    private record QuestionCheck(
            String correctAnswer,
            String explanation,
            boolean validOption
    ) {}
}