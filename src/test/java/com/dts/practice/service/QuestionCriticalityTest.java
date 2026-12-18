package com.dts.practice.service;

import com.dts.practice.client.ProgressSyncClient;
import com.dts.practice.entity.Exam;
import com.dts.practice.entity.ExamAnswer;
import com.dts.practice.entity.Question;
import com.dts.practice.enums.ExamStatus;
import com.dts.practice.repository.QuestionRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class QuestionCriticalityTest {
    private static final String BANK = TheoryBankScoringPolicy.MODERN_BANK;
    private final UUID user = UUID.randomUUID();
    private final Instant now = Instant.parse("2026-12-17T17:00:00Z");
    private final ProgressSyncClient sync = mock(ProgressSyncClient.class);
    private final QuestionRepository questions = mock(QuestionRepository.class);
    private final WrongQuestionProgressService review = new WrongQuestionProgressService(sync, questions);

    private Question question() {
        return Question.builder().id(632).bankVersion(BANK).chapter(1).correctAnswer("B")
                .isCritical(true).criticalLicenses(List.of("B")).build();
    }

    @ParameterizedTest
    @CsvSource({"A1,false", "A,false", "B1,false", "B,true"})
    void reviewUsesLicenseInsteadOfGlobalFlag(String license, boolean expected) {
        when(questions.findById(632)).thenReturn(Optional.of(question()));
        review.recordAnswer(user, license, BANK, 632, "D", now);
        verify(sync).syncQuestionProgress(user, license, BANK, 632, 1, expected, "REVIEW",
                null, true, now, "D", false);
    }

    @ParameterizedTest
    @CsvSource({"701,false", "632,true"})
    void practiceUsesTheExamSnapshotInsteadOfReloadingLiveData(int criticalId, boolean expected) {
        Exam exam = Exam.builder().userId(user).examType("A1").bankVersion(BANK)
                .criticalQuestionId(criticalId).mode("PRACTICE").build();
        Question snapshot = question();
        snapshot.setCriticalLicenses(null);
        review.recordPracticeAnswer(exam, snapshot, "D", now);
        verify(sync).syncQuestionProgress(user, "A1", BANK, 632, 1, expected, "REVIEW",
                null, true, now, "D", false);
        verifyNoInteractions(questions);
    }

    @Test
    void missingLicenseListDoesNotMarkEveryLicenseCritical() {
        Question q = question();
        q.setCriticalLicenses(null);
        when(questions.findById(632)).thenReturn(Optional.of(q));
        review.recordAnswer(user, "A", BANK, 632, "B", now);
        verify(sync).syncQuestionProgress(user, "A", BANK, 632, 1, false, "REVIEW",
                null, false, now, "B", true);
    }

    @ParameterizedTest
    @CsvSource({"dts-2026-600-v1,701,false", "dts-2026-600-v1,632,true", "legacy-v1,701,true"})
    void receiptUsesSessionCriticalIdForModernExamsAndGlobalFlagForLegacy(
            String bank, int criticalId, boolean expected) {
        RestClient.Builder local = RestClient.builder().baseUrl("http://progress.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(local).build();
        RestClient.Builder builder = mock(RestClient.Builder.class, RETURNS_SELF);
        when(builder.build()).thenReturn(local.build());
        var receipts = new ExamProgressReceiptService(null, null, questions, builder,
                "http://progress.test", "unit-test");
        Exam exam = Exam.builder().id(UUID.randomUUID()).examType("A1").userId(user)
                .criticalQuestionId(criticalId).bankVersion(bank).mode("EXAM")
                .startedAt(now.minusSeconds(60)).completedAt(now).totalQuestions(25)
                .correctCount(24).wrongCount(1).status(ExamStatus.COMPLETED).build();
        ExamAnswer answer = new ExamAnswer();
        answer.setQuestionId(632);
        answer.setSelectedAnswer("D");
        answer.setIsCorrect(false);
        when(questions.findAllById(List.of(632))).thenReturn(List.of(question()));
        server.expect(requestTo("http://progress.test/internal/v1/practice/exam-results"))
                .andRespond(withSuccess());
        server.expect(requestTo("http://progress.test/internal/v1/practice/question-progress"))
                .andExpect(jsonPath("$.licenseClass").value("A1"))
                .andExpect(jsonPath("$.questionId").value(632))
                .andExpect(jsonPath("$.critical").value(expected))
                .andExpect(jsonPath("$.needsReview").value(true))
                .andRespond(withSuccess());
        receipts.record(exam, List.of(answer), !expected);
        server.verify();
    }
}
