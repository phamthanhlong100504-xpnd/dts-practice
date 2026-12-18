package com.dts.practice.service;

import com.dts.practice.dto.response.ExamSessionResponse;
import com.dts.practice.entity.Exam;
import com.dts.practice.entity.Question;
import com.dts.practice.entity.PresetExamSet;
import com.dts.practice.repository.QuestionRepository;
import com.dts.practice.repository.PresetExamSetRepository;
import com.dts.practice.entity.ExamAnswer;
import com.dts.practice.enums.ExamStatus;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.repository.ExamAnswerRepository;
import com.dts.practice.repository.ExamRepository;
import com.dts.practice.security.JwtUserDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ExamRetryServiceTest {

    private static final String BANK = "dts-2026-600-v1";

    @Mock private ExamRepository examRepository;
    @Mock private ExamAnswerRepository examAnswerRepository;
    @Mock private ExamService examService;

    @Mock private QuestionRepository questions;
    @Mock private PresetExamSetRepository presets;
    @Mock private PresetExamSetValidator validator;

    @InjectMocks private ExamRetryService retryService;

    private JwtUserDetails user;
    private Exam source;
    private UUID newExamId;
    private List<ExamAnswer> savedAnswers;

    @BeforeEach
    void setUp() {
        user = new JwtUserDetails(UUID.randomUUID(), "testuser", List.of());
        newExamId = UUID.randomUUID();
        savedAnswers = new ArrayList<>();

        List<Integer> questionIds = new ArrayList<>();
        for (int id = 1; id <= 25; id++) {
            questionIds.add(id);
        }
        Collections.rotate(questionIds, 7);

        source = Exam.builder()
                .id(UUID.randomUUID())
                .userId(user.userId())
                .username(user.username())
                .fullName("Test User")
                .examType("A1")
                .bankVersion(BANK)
                .criticalQuestionId(questionIds.get(3))
                .presetExamSetId(UUID.randomUUID())
                .questionIds(List.copyOf(questionIds))
                .totalQuestions(25)
                .durationMinutes(19)
                .mode("PRACTICE")
                .status(ExamStatus.COMPLETED)
                .score(84)
                .correctCount(21)
                .wrongCount(4)
                .startedAt(Instant.now().minus(1, ChronoUnit.DAYS))
                .completedAt(Instant.now().minus(1, ChronoUnit.HOURS))
                .build();
    }

    @Test
    void retryCopiesExactPresetOrderAndCreatesCleanAnswers() {
        stubSuccessfulRetry();

        Instant before = Instant.now();
        ExamSessionResponse response = retryService.retryExam(source.getId(), user, false).session();
        Instant after = Instant.now();

        ArgumentCaptor<Exam> examCaptor = ArgumentCaptor.forClass(Exam.class);
        verify(examRepository).saveAndFlush(examCaptor.capture());
        Exam retry = examCaptor.getValue();

        assertEquals(newExamId, response.examId());
        assertNotEquals(source.getId(), response.examId());
        assertEquals(source.getQuestionIds(), retry.getQuestionIds());
        assertEquals(source.getExamType(), retry.getExamType());
        assertEquals(source.getBankVersion(), retry.getBankVersion());
        assertEquals(source.getMode(), retry.getMode());
        assertEquals(source.getDurationMinutes(), retry.getDurationMinutes());
        assertEquals(source.getCriticalQuestionId(), retry.getCriticalQuestionId());
        assertEquals(source.getPresetExamSetId(), retry.getPresetExamSetId());
        assertEquals(source.getQuestionIds().get(0), retry.getCurrentQuestionId());
        assertEquals(ExamStatus.IN_PROGRESS, retry.getStatus());
        assertNull(retry.getScore());
        assertTrue(!retry.getStartedAt().isBefore(before)
                && !retry.getStartedAt().isAfter(after));
        assertEquals(retry.getStartedAt().plus(19, ChronoUnit.MINUTES),
                retry.getExpiresAt());

        assertEquals(source.getQuestionIds(), savedAnswers.stream()
                .map(ExamAnswer::getQuestionId).toList());
        assertTrue(savedAnswers.stream().allMatch(answer ->
                answer.getExam() == retry
                        && answer.getSelectedAnswer() == null
                        && answer.getIsCorrect() == null
                        && answer.getAnsweredAt() == null
                        && !answer.isFlagged()));
        verify(examAnswerRepository).saveAllAndFlush(anyList());
        verify(examService).getExamSession(newExamId, user.userId());
        assertTrue(response.answers().isEmpty());
    }

    @Test
    void timeoutExamCanAlsoBeRetried() {
        source.setStatus(ExamStatus.TIMEOUT);
        stubSuccessfulRetry();

        ExamSessionResponse response = retryService.retryExam(source.getId(), user, false).session();

        assertEquals(newExamId, response.examId());
        verify(examRepository).saveAndFlush(any(Exam.class));
        verify(examAnswerRepository).saveAllAndFlush(anyList());
    }

    @Test
    void randomExamRetryKeepsItsOwnQuestionsAndExamMode() {
        source.setPresetExamSetId(null);
        source.setMode("EXAM");
        stubSuccessfulRetry();

        ExamSessionResponse response = retryService.retryExam(source.getId(), user, false).session();

        ArgumentCaptor<Exam> captor = ArgumentCaptor.forClass(Exam.class);
        verify(examRepository).saveAndFlush(captor.capture());
        assertNull(captor.getValue().getPresetExamSetId());
        assertEquals("EXAM", captor.getValue().getMode());
        assertEquals("EXAM", response.mode());
        assertEquals(source.getQuestionIds(), captor.getValue().getQuestionIds());
    }

    @Test
    void anotherUserCannotRetrySource() {
        when(examRepository.findByIdAndUserId(source.getId(), user.userId()))
                .thenReturn(Optional.empty());

        BusinessException error = assertThrows(BusinessException.class,
                () -> retryService.retryExam(source.getId(), user, false));

        assertEquals(HttpStatus.NOT_FOUND, error.getStatus());
        verify(examRepository, never()).saveAndFlush(any(Exam.class));
        verifyNoInteractions(examAnswerRepository, examService);
    }

    @Test
    void pausedExamCannotBeRetried() {
        source.setStatus(ExamStatus.PAUSED);
        when(examRepository.findByIdAndUserId(source.getId(), user.userId()))
                .thenReturn(Optional.of(source));

        BusinessException error = assertThrows(BusinessException.class,
                () -> retryService.retryExam(source.getId(), user, false));

        assertEquals("EXAM_NOT_FINISHED", error.getErrorCode());
        verify(examRepository, never()).saveAndFlush(any(Exam.class));
    }

    @Test
    void legacyBankCannotBeRetried() {
        source.setBankVersion("legacy-v1");
        when(examRepository.findByIdAndUserId(source.getId(), user.userId()))
                .thenReturn(Optional.of(source));

        BusinessException error = assertThrows(BusinessException.class,
                () -> retryService.retryExam(source.getId(), user, false));

        assertEquals("RETRY_BANK_UNAVAILABLE", error.getErrorCode());
        verify(examRepository, never()).saveAndFlush(any(Exam.class));
    }

    @Test
    void activeExamForSameLicenseBlocksRetry() {
        when(examRepository.findByIdAndUserId(source.getId(), user.userId()))
                .thenReturn(Optional.of(source));
        when(examRepository.existsByUserIdAndExamTypeAndStatusIn(
                user.userId(), "A1",
                List.of(ExamStatus.IN_PROGRESS, ExamStatus.PAUSED)
        )).thenReturn(true);

        BusinessException error = assertThrows(BusinessException.class,
                () -> retryService.retryExam(source.getId(), user, false));

        assertEquals("ACTIVE_EXAM_EXISTS", error.getErrorCode());
        verify(examRepository, never()).saveAndFlush(any(Exam.class));
        verifyNoInteractions(examAnswerRepository, examService);
    }

    @Test
    void databaseUniqueIndexAlsoBlocksConcurrentRetry() {
        when(examRepository.findByIdAndUserId(source.getId(), user.userId()))
                .thenReturn(Optional.of(source));
        stubCurrentQuestions();
        when(examRepository.saveAndFlush(any(Exam.class)))
                .thenThrow(new DataIntegrityViolationException(
                        "duplicate key uq_exams_one_active_per_user_license"
                ));

        BusinessException error = assertThrows(BusinessException.class,
                () -> retryService.retryExam(source.getId(), user, false));

        assertEquals("ACTIVE_EXAM_EXISTS", error.getErrorCode());
        verifyNoInteractions(examAnswerRepository, examService);
    }

    @Test
    void corruptOriginalQuestionIdsAreRejected() {
        source.setQuestionIds(List.of(1, 1));
        source.setTotalQuestions(2);
        when(examRepository.findByIdAndUserId(source.getId(), user.userId()))
                .thenReturn(Optional.of(source));

        BusinessException error = assertThrows(BusinessException.class,
                () -> retryService.retryExam(source.getId(), user, false));

        assertEquals(HttpStatus.CONFLICT, error.getStatus());
        verify(examRepository, never()).saveAndFlush(any(Exam.class));
    }

    private List<Question> validQuestions() {
        List<Question> rows = new ArrayList<>();
        int ordinary = 0;
        for (int id : source.getQuestionIds()) {
            boolean critical = id == source.getCriticalQuestionId();
            int n = critical ? 0 : ++ordinary;
            int chapter = n <= 8 ? 1 : n == 9 ? 2 : n == 10 ? 3 : n <= 18 ? 5 : 6;
            rows.add(Question.builder().id(id).chapter(chapter).isActive(true)
                    .questionText("Question " + id).bankVersion(BANK).applicableLicenses(List.of("A1"))
                    .criticalLicenses(critical ? List.of("A1") : List.of()).isCritical(critical).build());
        }
        return rows;
    }

    private void stubCurrentQuestions() {
        List<Question> rows = validQuestions();
        if (source.getPresetExamSetId() == null) {
            Collections.reverse(rows);
            when(questions.findAllById(source.getQuestionIds())).thenReturn(rows);
        } else {
            stubPreset(source.getPresetExamSetId(), rows);
        }
    }

    private void stubPreset(UUID id, List<Question> rows) {
        var active = PresetExamSet.builder().id(id).durationMinutes(19).build();
        when(presets.lockPublishedRetryVersions(source.getPresetExamSetId(), "A1", BANK))
                .thenReturn(List.of(active));
        when(validator.validate(active)).thenReturn(
                new PresetExamSetValidator.ValidatedPreset(rows, source.getCriticalQuestionId()));
    }

    @Test
    void changedPresetGuardsOldClientsThenUsesOnlyActiveVersionAndNewSnapshot() {
        UUID old = source.getPresetExamSetId(), published = UUID.randomUUID();
        var rows = validQuestions();
        rows.get(0).setId(903);
        var ids = source.getQuestionIds();
        stubSave();
        stubPreset(published, rows);
        var error = assertThrows(BusinessException.class, () -> retryService.retryExam(source.getId(), user, false));
        assertEquals("RETRY_CLIENT_OUTDATED", error.getErrorCode());
        verify(examRepository, never()).saveAndFlush(any());
        verifyNoInteractions(examAnswerRepository);
        var response = retryService.retryExam(source.getId(), user, true);
        var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                .valueToTree(com.dts.practice.dto.response.ApiResponse.ok(response)).path("data");
        assertEquals(published.toString(), json.path("presetExamSetId").asText());
        assertEquals(newExamId.toString(), json.path("examId").asText());
        assertTrue(json.path("questions").isArray());
        assertFalse(json.has("session"));
        var retry = savedAnswers.get(0).getExam();
        assertEquals(published, retry.getPresetExamSetId());
        assertEquals(903, retry.getCurrentQuestionId());
        assertEquals(rows.stream().map(Question::getId).toList(), retry.getQuestionIds());
        assertTrue(savedAnswers.stream().allMatch(a -> a.getQuestionSnapshot() != null));
        assertEquals(old, source.getPresetExamSetId());
        assertEquals(ids, source.getQuestionIds());
        assertEquals(84, source.getScore());
    }

    @Test
    void inactiveOrAmbiguousPresetNeverBecomesRandom() {
        when(examRepository.findByIdAndUserId(source.getId(), user.userId())).thenReturn(Optional.of(source));
        var set = new PresetExamSet();
        when(presets.lockPublishedRetryVersions(source.getPresetExamSetId(), "A1", BANK))
                .thenReturn(List.of()).thenReturn(List.of(set, set));
        for (int i=0;i<2;i++) {
            var error = assertThrows(BusinessException.class, () -> retryService.retryExam(source.getId(), user, true));
            assertEquals(HttpStatus.CONFLICT, error.getStatus());
        }
        verifyNoInteractions(examService, examAnswerRepository, validator);
        verify(examRepository, never()).saveAndFlush(any());
    }

    @Test
    void invalidPublishedMatrixCannotBeForced() {
        when(examRepository.findByIdAndUserId(source.getId(), user.userId())).thenReturn(Optional.of(source));
        var rows = validQuestions();
        rows.get(0).setChapter(5);
        stubPreset(UUID.randomUUID(), rows);
        assertThrows(BusinessException.class, () -> retryService.retryExam(source.getId(), user, true));
        verifyNoInteractions(examService, examAnswerRepository);
        verify(examRepository, never()).saveAndFlush(any());
    }

    @Test
    void obsoleteRandomGuardsOldClientsBeforeUsingExistingGenerator() {
        source.setPresetExamSetId(null);
        when(examRepository.findByIdAndUserId(source.getId(), user.userId())).thenReturn(Optional.of(source));
        var rows = validQuestions();
        rows.get(0).setDeletedAt(Instant.now());
        when(questions.findAllById(source.getQuestionIds())).thenReturn(rows);
        var error = assertThrows(BusinessException.class, () -> retryService.retryExam(source.getId(), user, false));
        assertEquals("RETRY_CLIENT_OUTDATED", error.getErrorCode());
        verifyNoInteractions(examService);
        var request = new com.dts.practice.dto.request.StartExamRequest("A1", null, null, "PRACTICE", "Test User");
        var fresh = mock(ExamSessionResponse.class);
        when(examService.startExam(user, request)).thenReturn(fresh);
        assertSame(fresh, retryService.retryExam(source.getId(), user, true).session());
        verifyNoInteractions(examAnswerRepository);
        verify(examRepository, never()).saveAndFlush(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "A1","A","B1","B","C1","C","D1","D2","D","BE","C1E","CE","D1E","D2E","DE"})
    void checksEachLicenseIncludingGroupedChapters(String license) {
        var rule = ExamMatrix.forClass(license);
        List<Question> rows = new ArrayList<>();
        rows.add(Question.builder().id(1).chapter(1).bankVersion(BANK).applicableLicenses(List.of(license))
                .isCritical(true).criticalLicenses(List.of(license)).build());
        rule.ordinaryByChapter().forEach((key, count) -> {
            var group = rule.chaptersFor(key);
            for (int i=0; i<count; i++) rows.add(Question.builder().id(rows.size()+1)
                    .chapter(group.get(group.size()-1)).bankVersion(BANK).applicableLicenses(List.of(license))
                    .isCritical(true).criticalLicenses(List.of("OTHER")).build());
        });
        assertTrue(ExamRetryService.matchesMatrix(rows, license, BANK, 1, rule));
        assertFalse(ExamRetryService.matchesMatrix(rows, license, BANK, 2, rule));
        var q = rows.get(1);
        q.setCriticalLicenses(List.of(license));
        assertFalse(ExamRetryService.matchesMatrix(rows, license, BANK, 1, rule));
        q.setCriticalLicenses(List.of());
        q.setApplicableLicenses(List.of("OTHER"));
        assertFalse(ExamRetryService.matchesMatrix(rows, license, BANK, 1, rule));
        q.setApplicableLicenses(List.of(license));
        q.setIsActive(false);
        assertFalse(ExamRetryService.matchesMatrix(rows, license, BANK, 1, rule));
        q.setIsActive(true);
        q.setBankVersion("old");
        assertFalse(ExamRetryService.matchesMatrix(rows, license, BANK, 1, rule));
    }

    private void stubSuccessfulRetry() {
        stubCurrentQuestions();
        stubSave();
    }

    private void stubSave() {
        when(examRepository.findByIdAndUserId(source.getId(), user.userId()))
                .thenReturn(Optional.of(source));
        when(examRepository.saveAndFlush(any(Exam.class)))
                .thenAnswer(invocation -> {
                    Exam retry = invocation.getArgument(0);
                    retry.setId(newExamId);
                    return retry;
                });
        when(examAnswerRepository.saveAllAndFlush(any()))
                .thenAnswer(invocation -> {
                    Iterable<ExamAnswer> rows = invocation.getArgument(0);
                    rows.forEach(savedAnswers::add);
                    return savedAnswers;
                });
        when(examService.getExamSession(newExamId, user.userId()))
                .thenAnswer(invocation -> {
                    Instant now = Instant.now();
                    return new ExamSessionResponse(
                            newExamId, "A1", "IN_PROGRESS", 25, 0, 19,
                            now.plus(19, ChronoUnit.MINUTES), source.getMode(),
                            List.of(), now, Map.of(), 1_140_000L,
                            source.getQuestionIds().get(0)
                    );
                });
    }

}