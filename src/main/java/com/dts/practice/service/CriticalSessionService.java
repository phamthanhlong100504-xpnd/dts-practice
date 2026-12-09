package com.dts.practice.service;

import com.dts.practice.dto.response.CriticalSessionResponse;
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
import java.util.Set;
import java.util.UUID;

import static com.dts.practice.service.ReviewSessionJsonSupport.StoredAnswer;

@Service
@RequiredArgsConstructor
public class CriticalSessionService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final com.dts.practice.client.ProgressSyncClient progressSyncClient;

    @Transactional
    public CriticalSessionResponse start(
            UUID userId, String licenseClass, String requestedMode
    ) {
        return start(userId, licenseClass, requestedMode, false);
    }

    @Transactional
    public CriticalSessionResponse start(
            UUID userId, String licenseClass, String requestedMode,
            boolean restart
    ) {
        String license = normalizeLicense(licenseClass);
        String mode = normalizeMode(requestedMode);

        if (restart && !"REVIEW".equals(mode)) {
            throw BusinessException.badRequest(
                    "restart is only supported for REVIEW"
            );
        }

        String lockKey =
                "critical:" + userId + ":" + license + ":" + CurrentQuestionBank.currentVersion();

        jdbcTemplate.query(
                "SELECT pg_advisory_xact_lock(hashtextextended(?::text, 0))",
                (RowCallbackHandler) rs -> {},
                lockKey
        );

        List<ActiveSession> active = jdbcTemplate.query("""
                SELECT id, mode
                FROM critical_question_sessions
                WHERE user_id = ?
                  AND license_class = ?
                  AND bank_version = ?
                  AND status = 'IN_PROGRESS'
                FOR UPDATE
                """,
                (rs, rowNum) -> new ActiveSession(
                        rs.getObject("id", UUID.class),
                        rs.getString("mode")
                ),
                userId, license, CurrentQuestionBank.currentVersion()
        );

        ActiveSession current = active.isEmpty() ? null : active.get(0);

        if (current != null && mode.equals(current.mode()) && !restart && "REVIEW".equals(mode)) {
            return get(current.id(), userId);
        }

        com.dts.practice.client.CriticalOverviewSyncDto overview =
                progressSyncClient.getCriticalOverview(userId, license);
        Map<Integer, com.dts.practice.client.CriticalOverviewSyncDto.CriticalItemSyncDto> progressMap = new HashMap<>();
        if (overview != null && overview.questions() != null) {
            for (com.dts.practice.client.CriticalOverviewSyncDto.CriticalItemSyncDto item : overview.questions()) {
                progressMap.put(item.questionId(), item);
            }
        }

        List<SnapshotQuestion> snapshot = jdbcTemplate.query("""
                SELECT q.id
                FROM questions q
                WHERE q.bank_version = ?
                  AND q.is_active = TRUE
                  AND q.is_critical = TRUE
                  AND jsonb_exists(q.critical_licenses, ?)
                ORDER BY q.source_question_id, q.id
                """,
                (rs, rowNum) -> {
                    int qId = rs.getInt("id");
                    com.dts.practice.client.CriticalOverviewSyncDto.CriticalItemSyncDto item = progressMap.get(qId);
                    boolean learned = item != null && Boolean.TRUE.equals(item.learned());
                    Instant answeredAt = null;
                    if (item != null && item.lastStudiedAt() != null) {
                        try {
                            answeredAt = java.time.OffsetDateTime.parse(item.lastStudiedAt()).toInstant();
                        } catch (Exception ignored) {}
                    }
                    return new SnapshotQuestion(
                            qId,
                            rowNum + 1,
                            learned,
                            "CONTINUE".equals(mode) && learned,
                            item != null ? item.selectedAnswer() : null,
                            item != null ? item.isCorrect() : null,
                            answeredAt
                    );
                },
                CurrentQuestionBank.currentVersion(), license
        );

        if (snapshot.isEmpty()) {
            throw BusinessException.conflict(
                    "No critical questions in the current bank"
            );
        }

        long alreadyLearned = snapshot.stream()
                .filter(SnapshotQuestion::canonicalLearned)
                .count();

        if ("REVIEW".equals(mode)
                && alreadyLearned != snapshot.size()) {
            throw BusinessException.of(
                    "CRITICAL_LEARNING_INCOMPLETE",
                    "Complete critical-question learning before review",
                    HttpStatus.CONFLICT
            );
        }

        if ("CONTINUE".equals(mode)
                && alreadyLearned == snapshot.size()) {
            throw BusinessException.of(
                    "CRITICAL_ALREADY_LEARNED",
                    "Critical-question learning is complete; start REVIEW",
                    HttpStatus.CONFLICT
            );
        }

        if (current != null) {
            if (mode.equals(current.mode()) && !restart) {
                return get(current.id(), userId);
            }
            boolean canSupersedeStaleContinue =
                    "REVIEW".equals(mode) && "CONTINUE".equals(current.mode()) && alreadyLearned == snapshot.size();
            if (!mode.equals(current.mode()) && !canSupersedeStaleContinue) {
                throw BusinessException.of(
                        "ACTIVE_CRITICAL_SESSION_EXISTS",
                        "Another critical-question round is in progress",
                        HttpStatus.CONFLICT
                );
            }
        }

        int cursor = snapshot.stream()
                .filter(question -> !question.initialLearned())
                .findFirst()
                .orElseThrow(() -> BusinessException.conflict(
                        "Review cursor is unavailable"
                ))
                .questionId();

        // Chỉ kết thúc vòng cũ sau khi đã validate bộ câu của vòng mới.
        // UPDATE và INSERT cùng transaction: INSERT lỗi thì UPDATE rollback.
        if (current != null) {
            int superseded = jdbcTemplate.update("""
                    UPDATE critical_question_sessions
                    SET status = 'SUPERSEDED',
                        completed_at = NOW(),
                        updated_at = NOW()
                    WHERE id = ?
                      AND user_id = ?
                      AND status = 'IN_PROGRESS'
                    """,
                    current.id(), userId
            );

            if (superseded != 1) {
                throw BusinessException.conflict(
                        "Review session changed while restarting"
                );
            }
        }

        List<Integer> initialLearnedIds = snapshot.stream()
                .filter(SnapshotQuestion::initialLearned)
                .map(SnapshotQuestion::questionId)
                .toList();

        // Bản ghi learned cũ có thể chưa lưu đáp án.
        // Chỉ khôi phục lựa chọn khi dữ liệu canonical thực sự có đáp án.
        Map<Integer, StoredAnswer> initialAnswers = new LinkedHashMap<>();
        for (SnapshotQuestion question : snapshot) {
            if (question.initialLearned()
                    && question.selectedAnswer() != null
                    && question.isCorrect() != null
                    && question.lastAnsweredAt() != null) {
                initialAnswers.put(
                        question.questionId(),
                        new StoredAnswer(
                                question.selectedAnswer(),
                                question.isCorrect(),
                                question.lastAnsweredAt()
                        )
                );
            }
        }

        UUID sessionId = jdbcTemplate.queryForObject("""
                INSERT INTO critical_question_sessions
                    (user_id, license_class, bank_version, mode,
                     current_question_id, total_questions,
                     initial_learned_ids, answers)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
                RETURNING id
                """,
                (rs, rowNum) -> rs.getObject(1, UUID.class),
                userId, license, CurrentQuestionBank.currentVersion(), mode,
                cursor, snapshot.size(),
                ReviewSessionJsonSupport.writeJson(objectMapper, initialLearnedIds),
                ReviewSessionJsonSupport.writeAnswers(objectMapper, initialAnswers)
        );

        return get(sessionId, userId);
    }

    @Transactional(readOnly = true)
    public CriticalSessionResponse get(UUID sessionId, UUID userId) {
        List<SessionRow> sessions = jdbcTemplate.query("""
                SELECT id, license_class, bank_version, mode, status,
                       total_questions, current_question_id,
                       initial_learned_ids::text AS initial_learned_ids_json,
                       answers::text AS answers_json,
                       started_at, completed_at
                FROM critical_question_sessions
                WHERE id = ? AND user_id = ?
                """,
                (rs, rowNum) -> new SessionRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("license_class"),
                        rs.getString("bank_version"),
                        rs.getString("mode"),
                        rs.getString("status"),
                        rs.getInt("total_questions"),
                        rs.getObject(
                                "current_question_id",
                                Integer.class
                        ),
                        rs.getString("initial_learned_ids_json"),
                        rs.getString("answers_json"),
                        rs.getTimestamp("started_at").toInstant(),
                        rs.getTimestamp("completed_at") == null
                                ? null
                                : rs.getTimestamp("completed_at")
                                        .toInstant()
                ),
                sessionId, userId
        );

        if (sessions.size() != 1) {
            throw BusinessException.notFound(
                    "Critical-question session not found"
            );
        }

        SessionRow session = sessions.get(0);
        Set<Integer> initialLearnedIds =
                ReviewSessionJsonSupport.parseIdSet(objectMapper, session.initialLearnedIdsJson());
        Map<Integer, StoredAnswer> storedAnswers =
                ReviewSessionJsonSupport.parseAnswers(objectMapper, session.answersJson());

        Set<Integer> bookmarkedIds = progressSyncClient.getBookmarks(userId, session.licenseClass());

        List<QuestionMeta> questionRows =
                jdbcTemplate.query("""
                        SELECT q.id AS question_id,
                               q.chapter,
                               q.question_text,
                               q.options::text AS options,
                               q.correct_answer,
                               q.explanation,
                               q.image_url,
                               q.media_file_id
                        FROM questions q
                        WHERE q.bank_version = ?
                          AND q.is_active = TRUE
                          AND q.is_critical = TRUE
                          AND jsonb_exists(q.critical_licenses, ?)
                        ORDER BY q.source_question_id, q.id
                        """,
                        (rs, rowNum) -> {
                            int qId = rs.getInt("question_id");
                            return new QuestionMeta(
                                    new CriticalSessionResponse.Question(
                                            qId,
                                            rowNum + 1,
                                            rs.getInt("chapter"),
                                            rs.getString("question_text"),
                                            parseOptions(rs.getString("options")),
                                            true,
                                            rs.getString("image_url"),
                                            rs.getObject("media_file_id", UUID.class),
                                            bookmarkedIds.contains(qId),
                                            initialLearnedIds.contains(qId)
                                    ),
                                    rs.getString("correct_answer"),
                                    rs.getString("explanation")
                            );
                        },
                        session.bankVersion(),
                        session.licenseClass()
                );

        if (questionRows.isEmpty()) {
            throw BusinessException.conflict(
                    "Critical-question snapshot is incomplete"
            );
        }

        List<CriticalSessionResponse.Question> questions = questionRows.stream()
                .map(QuestionMeta::question)
                .toList();

        Map<Integer, CriticalSessionResponse.Answer> answers =
                new LinkedHashMap<>();

        for (QuestionMeta row : questionRows) {
            int qId = row.question().questionId();
            StoredAnswer stored = storedAnswers.get(qId);
            if (stored != null) {
                answers.put(
                        qId,
                        new CriticalSessionResponse.Answer(
                                qId,
                                stored.selectedAnswer(),
                                stored.isCorrect(),
                                row.correctAnswer(),
                                row.explanation(),
                                stored.answeredAt()
                        )
                );
            }
        }

        int answered = (int) questions.stream()
                .filter(question -> question.learnedBeforeSession()
                        || answers.containsKey(question.questionId()))
                .count();

        int currentPosition = questions.stream()
                .filter(question -> question.questionId()
                        .equals(session.currentQuestionId()))
                .map(CriticalSessionResponse.Question::position)
                .findFirst()
                .orElse(1);

        return new CriticalSessionResponse(
                session.id(),
                session.licenseClass(),
                session.bankVersion(),
                session.mode(),
                session.status(),
                questions.size(),
                answered,
                currentPosition,
                questions.get(currentPosition - 1).questionId(),
                List.copyOf(questions),
                answers,
                session.startedAt(),
                session.completedAt()
        );
    }

    private Object parseOptions(String json) {
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (JsonProcessingException error) {
            throw BusinessException.conflict(
                    "Critical-question options are invalid"
            );
        }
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

    private static String normalizeMode(String value) {
        if (value == null || value.isBlank()) {
            throw BusinessException.badRequest(
                    "Mode is required"
            );
        }

        String mode =
                value.trim().toUpperCase(Locale.ROOT);

        if (!"CONTINUE".equals(mode)
                && !"REVIEW".equals(mode)) {
            throw BusinessException.badRequest(
                    "Mode must be CONTINUE or REVIEW"
            );
        }

        return mode;
    }

    private record ActiveSession(
            UUID id,
            String mode
    ) {}

    private record SnapshotQuestion(
            Integer questionId,
            int position,
            boolean canonicalLearned,
            boolean initialLearned,
            String selectedAnswer,
            Boolean isCorrect,
            Instant lastAnsweredAt
    ) {}

    private record QuestionMeta(
            CriticalSessionResponse.Question question,
            String correctAnswer,
            String explanation
    ) {}

    private record SessionRow(
            UUID id,
            String licenseClass,
            String bankVersion,
            String mode,
            String status,
            int totalQuestions,
            Integer currentQuestionId,
            String initialLearnedIdsJson,
            String answersJson,
            Instant startedAt,
            Instant completedAt
    ) {}
}