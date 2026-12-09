package com.dts.practice.service;

import com.dts.practice.dto.response.WrongReviewSessionResponse;
import com.dts.practice.exception.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static com.dts.practice.service.ReviewSessionJsonSupport.StoredAnswer;

@Service
@RequiredArgsConstructor
public class WrongReviewSessionService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final WrongQuestionProgressService wrongQuestionProgressService;
    private final com.dts.practice.client.ProgressSyncClient progressSyncClient;

    @Transactional
    public WrongReviewSessionResponse start(
            UUID userId,
            String licenseClass
    ) {
        String license = normalizeLicense(licenseClass);

        // Serialize concurrent starts for the same user, license and bank.
        // The partial unique index is the second layer of protection.
        String lockKey = userId + ":" + license + ":" + CurrentQuestionBank.currentVersion();
        jdbcTemplate.query(
                "SELECT pg_advisory_xact_lock(hashtextextended(?::text, 0))",
                (RowCallbackHandler) rs -> {},
                lockKey
        );

        List<UUID> active = jdbcTemplate.query("""
                SELECT id
                FROM wrong_question_review_sessions
                WHERE user_id = ?
                  AND license_class = ?
                  AND bank_version = ?
                  AND status = 'IN_PROGRESS'
                FOR UPDATE
                """,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                userId,
                license,
                CurrentQuestionBank.currentVersion()
        );

        if (!active.isEmpty()) {
            return get(active.get(0), userId);
        }

        List<WrongQuestionProgressService.ReviewState> snapshot =
                wrongQuestionProgressService.findNeedsReview(
                        userId,
                        license,
                        CurrentQuestionBank.currentVersion()
                );

        if (snapshot.isEmpty()) {
            throw BusinessException.of(
                    "NO_WRONG_QUESTIONS",
                    "No questions currently need review",
                    HttpStatus.CONFLICT
            );
        }

        List<Integer> questionIds = snapshot.stream()
                .map(WrongQuestionProgressService.ReviewState::questionId)
                .toList();

        UUID sessionId = jdbcTemplate.queryForObject("""
                INSERT INTO wrong_question_review_sessions
                    (user_id, license_class, bank_version, total_questions,
                     current_question_id, unanswered_count, question_ids, answers)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, '{}'::jsonb)
                RETURNING id
                """,
                (rs, rowNum) -> rs.getObject(1, UUID.class),
                userId,
                license,
                CurrentQuestionBank.currentVersion(),
                snapshot.size(),
                snapshot.get(0).questionId(),
                snapshot.size(),
                ReviewSessionJsonSupport.writeJson(objectMapper, questionIds)
        );

        return get(sessionId, userId);
    }

    @Transactional(readOnly = true)
    public WrongReviewSessionResponse get(
            UUID sessionId,
            UUID userId
    ) {
        List<SessionRow> sessions = jdbcTemplate.query("""
                SELECT id, license_class, bank_version, status,
                       total_questions, current_question_id,
                       answered_questions, correct_count, wrong_count,
                       unanswered_count, remaining_count,
                       question_ids::text AS question_ids_json,
                       answers::text AS answers_json,
                       started_at, completed_at
                FROM wrong_question_review_sessions
                WHERE id = ? AND user_id = ?
                """,
                (rs, rowNum) -> new SessionRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("license_class"),
                        rs.getString("bank_version"),
                        rs.getString("status"),
                        rs.getInt("total_questions"),
                        rs.getInt("current_question_id"),
                        rs.getInt("answered_questions"),
                        rs.getInt("correct_count"),
                        rs.getInt("wrong_count"),
                        rs.getInt("unanswered_count"),
                        rs.getObject("remaining_count") == null
                                ? null
                                : rs.getLong("remaining_count"),
                        rs.getString("question_ids_json"),
                        rs.getString("answers_json"),
                        rs.getTimestamp("started_at").toInstant(),
                        rs.getTimestamp("completed_at") == null
                                ? null
                                : rs.getTimestamp("completed_at").toInstant()
                ),
                sessionId,
                userId
        );

        if (sessions.size() != 1) {
            throw BusinessException.notFound(
                    "Wrong-question review session not found"
            );
        }

        SessionRow session = sessions.get(0);
        if (!CurrentQuestionBank.currentVersion().equals(session.bankVersion())) {
            throw BusinessException.conflict(
                    "Question bank version changed; start a new review"
            );
        }

        List<Integer> questionIds =
                ReviewSessionJsonSupport.parseIdList(objectMapper, session.questionIdsJson());
        Map<Integer, StoredAnswer> storedAnswers =
                ReviewSessionJsonSupport.parseAnswers(objectMapper, session.answersJson());

        java.util.Set<Integer> bookmarkedIds = progressSyncClient.getBookmarks(userId, session.licenseClass());
        List<WrongQuestionProgressService.ReviewState> activeWrongList =
                wrongQuestionProgressService.findNeedsReview(
                        userId,
                        session.licenseClass(),
                        session.bankVersion()
                );
        Map<Integer, WrongQuestionProgressService.ReviewState> wrongStates = new HashMap<>();
        for (WrongQuestionProgressService.ReviewState state : activeWrongList) {
            wrongStates.put(state.questionId(), state);
        }

        List<WrongReviewSessionResponse.Question> questions =
                jdbcTemplate.query("""
                        WITH snapshot AS (
                            SELECT value::integer AS question_id,
                                   ordinality::integer AS question_order
                            FROM jsonb_array_elements_text(?::jsonb) WITH ORDINALITY
                        )
                        SELECT sq.question_id,
                               sq.question_order,
                               q.chapter,
                               q.question_text,
                               q.options::text AS options,
                               q.correct_answer,
                               q.explanation,
                               q.image_url,
                               q.media_file_id,
                               (
                                   q.is_critical
                                   AND jsonb_exists(
                                       COALESCE(
                                           q.critical_licenses,
                                           '[]'::jsonb
                                       ),
                                       ?
                                   )
                               ) AS critical_for_license
                        FROM snapshot sq
                        JOIN questions q
                          ON q.id = sq.question_id
                        WHERE q.bank_version = ?
                          AND jsonb_exists(
                              q.applicable_licenses,
                              ?
                          )
                        ORDER BY sq.question_order
                        """,
                        (rs, rowNum) -> {
                            int qId = rs.getInt("question_id");
                            WrongQuestionProgressService.ReviewState wrongState = wrongStates.get(qId);
                            return new WrongReviewSessionResponse.Question(
                                    qId,
                                    rs.getInt("question_order"),
                                    rs.getInt("chapter"),
                                    chapterTitle(rs.getInt("chapter")),
                                    rs.getString("question_text"),
                                    parseOptions(rs.getString("options")),
                                    rs.getBoolean("critical_for_license"),
                                    rs.getString("correct_answer"),
                                    rs.getString("explanation"),
                                    rs.getString("image_url"),
                                    rs.getObject("media_file_id", UUID.class),
                                    wrongState != null ? wrongState.previousWrongAnswer() : null,
                                    wrongState != null ? wrongState.lastWrongAt() : null,
                                    bookmarkedIds.contains(qId)
                            );
                        },
                        ReviewSessionJsonSupport.writeJson(objectMapper, questionIds),
                        session.licenseClass(),
                        session.bankVersion(),
                        session.licenseClass()
                );

        if (questions.size() != session.totalQuestions()) {
            throw BusinessException.conflict(
                    "Review snapshot is incomplete"
            );
        }

        Map<Integer, WrongReviewSessionResponse.Answer> answers =
                new LinkedHashMap<>();

        for (WrongReviewSessionResponse.Question question : questions) {
            StoredAnswer stored = storedAnswers.get(question.questionId());
            if (stored != null) {
                answers.put(
                        question.questionId(),
                        new WrongReviewSessionResponse.Answer(
                                stored.selectedAnswer(),
                                stored.isCorrect(),
                                stored.answeredAt()
                        )
                );
            }
        }

        Integer currentPosition = questions.stream()
                .filter(question ->
                        question.questionId().equals(
                                session.currentQuestionId()
                        )
                )
                .map(
                        WrongReviewSessionResponse.Question::position
                )
                .findFirst()
                .orElseThrow(() -> BusinessException.conflict(
                        "Review cursor is invalid"
                ));

        boolean completed = "COMPLETED".equals(session.status());

        int answered = completed
                ? session.answeredQuestions()
                : answers.size();

        int correct = completed
                ? session.correctCount()
                : (int) answers.values().stream()
                        .filter(answer ->
                                Boolean.TRUE.equals(
                                        answer.isCorrect()
                                )
                        )
                        .count();

        int wrong = completed
                ? session.wrongCount()
                : answered - correct;

        int unanswered = completed
                ? session.unansweredCount()
                : session.totalQuestions() - answered;

        long remaining = completed
                ? session.remainingCount()
                : activeWrongList.size();

        return new WrongReviewSessionResponse(
                session.id(),
                session.licenseClass(),
                session.bankVersion(),
                session.status(),
                session.totalQuestions(),
                currentPosition,
                session.currentQuestionId(),
                List.copyOf(questions),
                answers,
                answered,
                correct,
                wrong,
                unanswered,
                remaining,
                session.startedAt(),
                session.completedAt()
        );
    }

    private Object parseOptions(String json) {
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (JsonProcessingException error) {
            throw BusinessException.conflict(
                    "Review question options are invalid"
            );
        }
    }

    private static String normalizeLicense(String value) {
        if (value == null || value.isBlank()) {
            throw BusinessException.badRequest(
                    "License class is required"
            );
        }

        String license = value.trim().toUpperCase(Locale.ROOT);
        ExamMatrix.forClass(license);
        return license;
    }

    private static String chapterTitle(int chapter) {
        return switch (chapter) {
            case 1 ->
                    "Quy định chung và quy tắc giao thông đường bộ";
            case 2 ->
                    "Văn hóa giao thông, đạo đức người lái xe, "
                    + "kỹ năng PCCC và cứu hộ, cứu nạn";
            case 3 ->
                    "Kỹ thuật lái xe";
            case 4 ->
                    "Cấu tạo và sửa chữa";
            case 5 ->
                    "Báo hiệu đường bộ";
            case 6 ->
                    "Giải thế sa hình và kỹ năng xử lý "
                    + "tình huống giao thông";
            default -> throw BusinessException.conflict(
                    "Invalid question chapter"
            );
        };
    }

    private record SessionRow(
            UUID id,
            String licenseClass,
            String bankVersion,
            String status,
            int totalQuestions,
            int currentQuestionId,
            int answeredQuestions,
            int correctCount,
            int wrongCount,
            int unansweredCount,
            Long remainingCount,
            String questionIdsJson,
            String answersJson,
            Instant startedAt,
            Instant completedAt
    ) {}
}