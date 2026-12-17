package com.dts.practice.dto.response;

/** Read-only verdict for Progress. No chapter state is updated in Practice. */
public record ChapterAnswerCheck(
        String licenseClass, String bankVersion, int chapterId, int questionId,
        String selectedAnswer, String correctAnswer, boolean correct,
        boolean critical, String explanation
) {}
