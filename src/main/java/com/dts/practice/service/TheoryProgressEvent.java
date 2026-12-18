package com.dts.practice.service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Both live delivery and recovery must derive the same identity from persisted facts. */
public record TheoryProgressEvent(UUID id, Map<String, Object> payload) {
    public record Scope(UUID userId, String license, String bank) {}

    public static TheoryProgressEvent examMiss(Scope scope, UUID examId, int question, int chapter,
                                               boolean critical, Instant completed, String answer) {
        var payload = base(scope, question, chapter, critical, "REVIEW", completed);
        payload.put("needsReview", true);
        // Keep exam misses out of the chapter answer count.
        payload.put("examWrongAnswer", answer.trim());
        return create("exam-wrong:" + examId + ":" + question, payload);
    }

    public static TheoryProgressEvent study(Scope scope, int question, int chapter, boolean critical,
            String dimension, Boolean learned, Boolean needsReview, Instant at, String answer, Boolean correct) {
        var payload = base(scope, question, chapter, critical, dimension, at);
        if (learned != null) payload.put("learned", learned);
        if (needsReview != null) payload.put("needsReview", needsReview);
        if (answer != null && !answer.isBlank()) payload.put("selectedAnswer", answer.trim());
        if (correct != null) payload.put("isCorrect", correct);
        return create("study:" + scope.userId() + ":" + scope.license() + ":" + scope.bank() + ":"
                + question + ":" + dimension + ":" + at.truncatedTo(ChronoUnit.MICROS)
                + ":" + payload.get("selectedAnswer"), payload);
    }

    private static Map<String, Object> base(Scope scope, int question, int chapter, boolean critical,
                                             String dimension, Instant at) {
        var payload = new HashMap<String,Object>();
        payload.put("eventType", "QUESTION_PROGRESS_CHANGED");
        payload.put("schemaVersion", 1);
        payload.put("source", "dts-practice");
        payload.put("eventSequence", at.toEpochMilli());
        payload.put("userId", scope.userId());
        payload.put("licenseClass", scope.license());
        payload.put("bankVersion", scope.bank());
        payload.put("questionId", question);
        payload.put("chapterId", chapter);
        payload.put("critical", critical);
        payload.put("dimension", dimension);
        payload.put("studiedAt", at.truncatedTo(ChronoUnit.MICROS));
        return payload;
    }

    private static TheoryProgressEvent create(String key, Map<String,Object> payload) {
        UUID id = UUID.nameUUIDFromBytes(("dts-practice:" + key).getBytes(StandardCharsets.UTF_8));
        payload.put("eventId", id);
        return new TheoryProgressEvent(id, Map.copyOf(payload));
    }
}
