package com.dts.practice.learning;

import com.dts.practice.entity.Exam;
import com.dts.practice.entity.ExamAnswer;
import com.dts.practice.enums.ExamStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TheoryExamLearningEventTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final UUID EXAM_ID = UUID.fromString("4a14ef0b-c315-4be9-b2df-a80bec51d63b");

    static Exam exam() {
        return Exam.builder().id(EXAM_ID).userId(UUID.fromString("20b7ad33-6e54-4caa-a5d6-eea4dd2e1c58"))
                .status(ExamStatus.COMPLETED).bankVersion("fixture-theory").examType("B")
                .completedAt(Instant.parse("2026-12-04T00:00:01.554Z")).questionIds(List.of(1, 2, 3))
                .totalQuestions(3).build();
    }

    static List<ExamAnswer> answers() {
        List<ExamAnswer> result = new ArrayList<>();
        for (int id : List.of(1, 2, 3)) {
            String snapshot = """
                    {"id":%d,"sourceQuestionId":%d,"bankVersion":"fixture-theory","questionText":"Fixture",
                     "correctAnswer":"A","options":[{"label":"A","text":"Fixture A"}],"mediaFileId":null,
                     "learningIdentity":{"contentBuilderQuestionId":"86c2ef10-6b52-4d84-8cd4-%012d",
                                         "questionVersion":1,"applicableLicenses":["B"],"criticalLicenses":[]}}
                    """.formatted(id, id, id);
            result.add(ExamAnswer.builder().questionId(id).questionSnapshot(snapshot)
                    .selectedAnswer(id == 3 ? null : id == 1 ? "A" : "B")
                    .isCorrect(id == 3 ? null : id == 1).build());
        }
        return result;
    }

    @Test
    void finalizedSnapshotProducesConsistentThreeOutcomeManifest() throws Exception {
        var exam = exam();
        var answers = answers();
        var first = TheoryExamLearningEvent.create(exam, answers, JSON);
        Collections.reverse(answers);
        var second = TheoryExamLearningEvent.create(exam, answers, JSON);
        assertEquals(first.id(), second.id());
        assertEquals(first.payload(), second.payload());

        var envelope = JSON.readTree(LearningEventCodec.encode(first.payload()));
        assertEquals("dts-practice", envelope.path("sourceService").asText());
        assertEquals("theory-exam:" + EXAM_ID, envelope.path("resultKey").asText());
        assertEquals(3, envelope.path("manifest").path("expectedCount").asInt());
        assertEquals(List.of("CORRECT", "INCORRECT", "UNANSWERED"),
                java.util.stream.StreamSupport.stream(envelope.path("items").spliterator(), false)
                        .map(item -> item.path("outcome").asText()).toList());
        for (int i = 0; i < 3; i++) {
            var item = envelope.path("items").path(i);
            var key = envelope.path("manifest").path("items").path(i);
            assertEquals(item.path("sourceOutcomeKey"), key.path("sourceOutcomeKey"));
            assertEquals(item.path("sourceRevision"), key.path("sourceRevision"));
            assertTrue(key.path("itemHash").asText().matches("[0-9a-f]{64}"));
        }
    }

    @Test
    void noFallbackForLegacyIdentityMissingOutcomeOrIncompleteSession() {
        var exam = exam();
        var answers = answers();
        assertThrows(TheoryExamLearningEvent.Unverified.class,
                () -> TheoryExamLearningEvent.create(exam, answers.subList(0, 2), JSON));
        answers.getFirst().setIsCorrect(null);
        assertThrows(TheoryExamLearningEvent.Unverified.class, () -> TheoryExamLearningEvent.create(exam, answers, JSON));
        answers.getFirst().setIsCorrect(true);
        answers.getFirst().setQuestionSnapshot(answers.getFirst().getQuestionSnapshot()
                .replace("contentBuilderQuestionId", "unverifiedId"));
        assertThrows(TheoryExamLearningEvent.Unverified.class, () -> TheoryExamLearningEvent.create(exam, answers, JSON));
    }
}
