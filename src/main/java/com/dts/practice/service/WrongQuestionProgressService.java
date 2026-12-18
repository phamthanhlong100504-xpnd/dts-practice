package com.dts.practice.service;

import com.dts.practice.client.ProgressSyncClient;
import com.dts.practice.client.WrongQuestionSyncDto;
import com.dts.practice.entity.Exam;
import com.dts.practice.entity.Question;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.repository.QuestionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class WrongQuestionProgressService {

    private final ProgressSyncClient progressSyncClient;
    private final QuestionRepository questionRepository;

    @Transactional
    public void recordAnswer(UUID userId, String licenseClass, String bankVersion,
                             Integer questionId, String selectedAnswer, Instant answeredAt) {
        if (userId == null || questionId == null || selectedAnswer == null) {
            return;
        }

        Question question = questionRepository.findById(questionId).orElse(null);
        syncAnswer(userId, licenseClass, bankVersion, questionId, question, selectedAnswer, answeredAt,
                QuestionCriticality.forLicense(question, licenseClass));
    }

    @Transactional
    public void recordPracticeAnswer(Exam exam, Question question, String selectedAnswer, Instant answeredAt) {
        syncAnswer(exam.getUserId(), exam.getExamType(), exam.getBankVersion(), question.getId(),
                question, selectedAnswer, answeredAt, QuestionCriticality.forExam(exam, question.getId(), question));
    }

    private void syncAnswer(UUID userId, String licenseClass, String bankVersion, Integer questionId,
                            Question question, String selectedAnswer, Instant answeredAt, boolean isCritical) {
        int chapterId = (question != null && question.getChapter() != null) ? question.getChapter() : 1;
        String normalizedAnswer = selectedAnswer.trim().toUpperCase(Locale.ROOT);
        boolean isCorrect = question != null && normalizedAnswer.equalsIgnoreCase(question.getCorrectAnswer());

        // When answered correctly, needsReview becomes false. When wrong, needsReview remains true.
        progressSyncClient.syncQuestionProgress(
                userId,
                licenseClass,
                bankVersion,
                questionId,
                chapterId,
                isCritical,
                "REVIEW",
                null,
                !isCorrect,
                answeredAt != null ? answeredAt : Instant.now(),
                normalizedAnswer,
                isCorrect
        );
    }

    @Transactional(readOnly = true)
    public long countNeedsReview(
            UUID userId,
            String licenseClass,
            String bankVersion
    ) {
        return findNeedsReview(userId, licenseClass, bankVersion).size();
    }

    @Transactional(readOnly = true)
    public List<ReviewState> findNeedsReview(
            UUID userId,
            String licenseClass,
            String bankVersion
    ) {
        String license = normalizeLicense(licenseClass);
        List<WrongQuestionSyncDto> wrongItems = progressSyncClient.getWrongQuestions(userId, license);
        if (wrongItems == null || wrongItems.isEmpty()) {
            return List.of();
        }

        return wrongItems.stream()
                .map(item -> new ReviewState(
                        item.questionId(),
                        item.lastWrongAnswer(),
                        item.lastWrongAt() != null ? item.lastWrongAt() : item.lastAnsweredAt()
                ))
                .toList();
    }

    private static String normalizeLicense(String value) {
        if (value == null || value.isBlank()) {
            throw BusinessException.badRequest("License class is required");
        }
        String license = value.trim().toUpperCase(Locale.ROOT);
        ExamMatrix.forClass(license);
        return license;
    }

    public record ReviewState(
            Integer questionId,
            String previousWrongAnswer,
            Instant lastWrongAt
    ) {}
}
