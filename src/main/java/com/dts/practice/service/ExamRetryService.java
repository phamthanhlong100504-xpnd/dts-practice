package com.dts.practice.service;

import com.dts.practice.dto.request.StartExamRequest;
import com.dts.practice.dto.response.ExamSessionResponse;
import com.dts.practice.entity.Exam;
import com.dts.practice.entity.ExamAnswer;
import com.dts.practice.entity.Question;
import com.dts.practice.enums.ExamStatus;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.repository.ExamAnswerRepository;
import com.dts.practice.repository.ExamRepository;
import com.dts.practice.repository.PresetExamSetRepository;
import com.dts.practice.repository.QuestionRepository;
import com.dts.practice.security.JwtUserDetails;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ExamRetryService {
    private static final String ACTIVE_INDEX =
            "uq_exams_one_active_per_user_license";

    private final ExamRepository examRepository;
    private final ExamAnswerRepository examAnswerRepository;
    private final ExamService examService;
    private final QuestionRepository questionRepository;
    private final PresetExamSetRepository presets;
    private final PresetExamSetValidator validator;

    // Keep the original session JSON flat for existing clients. The active ID
    // lets Mobile return to the correct preset after pausing a new attempt.
    public record RetrySession(@JsonUnwrapped ExamSessionResponse session,
                               @JsonInclude(JsonInclude.Include.NON_NULL) UUID presetExamSetId) {}

    @Transactional
    public RetrySession retryExam(UUID sourceExamId, JwtUserDetails user, boolean currentPolicy) {
        Exam source = examRepository
                .findByIdAndUserId(sourceExamId, user.userId())
                .orElseThrow(() -> BusinessException.notFound("Exam not found"));

        if (source.getStatus() != ExamStatus.COMPLETED
                && source.getStatus() != ExamStatus.TIMEOUT) {
            throw BusinessException.of(
                    "EXAM_NOT_FINISHED",
                    "Finish the exam before retrying it",
                    HttpStatus.CONFLICT
            );
        }

        // Lịch sử legacy vẫn xem được, nhưng không đưa câu cũ vào bài mới.
        if (!CurrentQuestionBank.currentVersion().equals(source.getBankVersion())) {
            throw BusinessException.of(
                    "RETRY_BANK_UNAVAILABLE",
                    "This question bank is no longer available for retry",
                    HttpStatus.CONFLICT
            );
        }

        List<Integer> questionIds = source.getQuestionIds();
        if (questionIds == null || questionIds.isEmpty() || questionIds.stream().anyMatch(Objects::isNull)
                || new HashSet<>(questionIds).size() != questionIds.size()
                || !Objects.equals(source.getTotalQuestions(), questionIds.size())
                || source.getDurationMinutes() == null
                || source.getDurationMinutes() <= 0
                || source.getMode() == null
                || (!"EXAM".equals(source.getMode())
                    && !"PRACTICE".equals(source.getMode()))) {
            throw BusinessException.conflict("Original exam cannot be retried");
        }

        if (examRepository.existsByUserIdAndExamTypeAndStatusIn(
                user.userId(),
                source.getExamType(),
                List.of(ExamStatus.IN_PROGRESS, ExamStatus.PAUSED)
        )) {
            throw activeExamExists(source.getExamType());
        }

        String license = source.getExamType();
        ExamMatrix.Rule rule = ExamMatrix.forClass(license);
        UUID presetId = source.getPresetExamSetId();
        Integer criticalId = source.getCriticalQuestionId();
        List<Question> questions;
        if (presetId != null) {
            var versions = presets.lockPublishedRetryVersions(presetId, license, source.getBankVersion());
            if (versions.size() != 1 || versions.get(0).isHasMissingQuestions()) {
                throw BusinessException.conflict("Bộ đề chưa có phiên bản khả dụng. Vui lòng chọn bộ đề khác.");
            }
            var active = versions.get(0);
            var validated = validator.validate(active);
            questions = validated.questions();
            criticalId = validated.criticalQuestionId();
            if (!matchesMatrix(questions, license, source.getBankVersion(), criticalId, rule)
                    || active.getDurationMinutes() != rule.durationMinutes()) {
                throw BusinessException.conflict("Bộ đề hiện chưa khả dụng. Vui lòng chọn bộ đề khác.");
            }
            presetId = active.getId();
            questionIds = questions.stream().map(Question::getId).toList();
            if (!presetId.equals(source.getPresetExamSetId()) || !questionIds.equals(source.getQuestionIds())
                    || !criticalId.equals(source.getCriticalQuestionId())
                    || source.getDurationMinutes() != rule.durationMinutes()) {
                requireCurrentClient(currentPolicy);
            }
        } else {
            questions = questionRepository.findAllById(questionIds);
            if (questionIds.size() != rule.totalQuestions() || source.getDurationMinutes() != rule.durationMinutes()
                    || !matchesMatrix(questions, license, source.getBankVersion(), criticalId, rule)) {
                requireCurrentClient(currentPolicy);
                return new RetrySession(examService.startExam(user,
                        new StartExamRequest(license, null, null, source.getMode(), source.getFullName())), null);
            }
        }
        Map<Integer, Question> questionsById = questions.stream()
                .collect(Collectors.toMap(Question::getId, q -> q));
        if (!questionsById.keySet().equals(new HashSet<>(questionIds))) {
            throw BusinessException.conflict("Danh sách câu hỏi chưa đầy đủ.");
        }

        Instant now = Instant.now();
        Exam retry = Exam.builder()
                .userId(user.userId())
                .username(user.username())
                .fullName(source.getFullName())
                .examType(source.getExamType())
                .bankVersion(source.getBankVersion())
                .criticalQuestionId(criticalId)
                .presetExamSetId(presetId)
                .questionIds(List.copyOf(questionIds))
                .currentQuestionId(questionIds.get(0))
                .totalQuestions(rule.totalQuestions())
                .durationMinutes(rule.durationMinutes())
                .expiresAt(now.plus(rule.durationMinutes(), ChronoUnit.MINUTES))
                .mode(source.getMode())
                .status(ExamStatus.IN_PROGRESS)
                .startedAt(now)
                .build();

        try {
            retry = examRepository.saveAndFlush(retry);
        } catch (DataIntegrityViolationException error) {
            if (isActiveIndexViolation(error)) {
                throw activeExamExists(source.getExamType());
            }
            throw error;
        }

        Exam savedRetry = retry;
        List<ExamAnswer> newAnswers = questionIds.stream()
                .map(questionId -> ExamAnswer.builder()
                        .exam(savedRetry)
                        .questionId(questionId)
                        .questionSnapshot(
                                QuestionSnapshotHelper.encode(
                                        null,
                                        questionsById.get(questionId)
                                )
                        )
                        .flagged(false)
                        .build())
                .toList();

        examAnswerRepository.saveAllAndFlush(newAnswers);
        return new RetrySession(examService.getExamSession(savedRetry.getId(), user.userId()), presetId);
    }

    // Older clients reject any change of question IDs after creating a session.
    // Stop before inserting the exam so the learner has no unreachable timer.
    private static void requireCurrentClient(boolean currentPolicy) {
        if (!currentPolicy) {
            throw BusinessException.of("RETRY_CLIENT_OUTDATED",
                    "Vui lòng cập nhật ứng dụng hoặc bắt đầu bài mới từ mục Thi thử.",
                    HttpStatus.CONFLICT);
        }
    }

    static boolean matchesMatrix(List<Question> questions, String license, String bank,
                                 Integer criticalId, ExamMatrix.Rule rule) {
        if (questions.size() != rule.totalQuestions() || criticalId == null) return false;
        var seen = new HashSet<Integer>();
        var counts = new java.util.HashMap<Integer, Integer>();
        for (Question q : questions) {
            if (q == null || q.getId() == null || !seen.add(q.getId())
                    || !bank.equals(q.getBankVersion()) || !Boolean.TRUE.equals(q.getIsActive())
                    || q.getDeletedAt() != null || q.getApplicableLicenses() == null
                    || !q.getApplicableLicenses().contains(license)) return false;
            boolean pinned = criticalId.equals(q.getId());
            boolean listed = q.getCriticalLicenses() != null && q.getCriticalLicenses().contains(license);
            if (pinned != listed || pinned != QuestionCriticality.forLicense(q, license)) return false;
            if (pinned) continue;
            if (q.getChapter() == null) return false;
            counts.merge(q.getChapter(), 1, Integer::sum);
        }
        return seen.contains(criticalId) && rule.ordinaryByChapter().entrySet().stream().allMatch(quota ->
                rule.chaptersFor(quota.getKey()).stream().mapToInt(ch -> counts.getOrDefault(ch, 0)).sum()
                        == quota.getValue());
    }

    private BusinessException activeExamExists(String licenseClass) {
        return BusinessException.of(
                "ACTIVE_EXAM_EXISTS",
                "Bạn đang có một bài " + licenseClass + " chưa hoàn thành.",
                HttpStatus.CONFLICT
        );
    }

    private boolean isActiveIndexViolation(Throwable error) {
        Throwable cause = error;
        while (cause != null) {
            if (cause instanceof org.hibernate.exception.ConstraintViolationException
                    constraint
                    && ACTIVE_INDEX.equals(constraint.getConstraintName())) {
                return true;
            }
            if (cause.getMessage() != null
                    && cause.getMessage().contains(ACTIVE_INDEX)) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }
}
