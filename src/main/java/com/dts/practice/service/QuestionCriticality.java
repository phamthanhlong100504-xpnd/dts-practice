package com.dts.practice.service;

import com.dts.practice.entity.Exam;
import com.dts.practice.entity.Question;

import java.util.Locale;

/** A bank-wide flag alone cannot classify a question for a particular learner. */
final class QuestionCriticality {
    private QuestionCriticality() {}

    static boolean forLicense(Question question, String license) {
        return question != null && Boolean.TRUE.equals(question.getIsCritical())
                && license != null && question.getCriticalLicenses() != null
                && question.getCriticalLicenses().contains(license.trim().toUpperCase(Locale.ROOT));
    }

    static boolean forExam(Exam exam, Integer questionId, Question question) {
        // Match scoring even if the bank was edited after the session started.
        if (TheoryBankScoringPolicy.usesModernExamMatrix(exam.getBankVersion())) {
            return questionId != null && questionId.equals(exam.getCriticalQuestionId());
        }
        return question != null && Boolean.TRUE.equals(question.getIsCritical());
    }
}
