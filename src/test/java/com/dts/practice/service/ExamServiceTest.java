package com.dts.practice.service;

import com.dts.practice.dto.request.StartExamRequest;
import com.dts.practice.dto.request.SubmitAnswerRequest;
import com.dts.practice.dto.response.ExamHistoryResponse;
import com.dts.practice.dto.response.ExamResultResponse;
import com.dts.practice.dto.response.ExamSessionResponse;
import com.dts.practice.dto.response.QuestionResponse;
import com.dts.practice.dto.response.SubmitAnswerResponse;
import com.dts.practice.entity.Exam;
import com.dts.practice.entity.ExamAnswer;
import com.dts.practice.entity.Question;
import com.dts.practice.enums.ExamStatus;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.mapper.ExamMapper;
import com.dts.practice.mapper.QuestionMapper;
import com.dts.practice.repository.ExamAnswerRepository;
import com.dts.practice.repository.ExamRepository;
import com.dts.practice.repository.QuestionRepository;
import com.dts.practice.security.JwtUserDetails;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ExamServiceTest {

    private static final String BANK = "dts-2026-600-v1";

    @Mock
    private ExamRepository examRepository;

    @Mock
    private ExamAnswerRepository examAnswerRepository;

    @Mock
    private QuestionRepository questionRepository;

    @Mock
    private QuestionMapper questionMapper;

    @Mock
    private ExamMapper examMapper;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private ExamProgressReceiptService examProgressReceiptService;

    @Mock
    private WrongQuestionProgressService wrongQuestionProgressService;

    @Mock
    private PracticeResultEventPublisher practiceResultEventPublisher;

    @Mock
    private LearningProgressEventPublisher learningProgressEventPublisher;

    @InjectMocks
    private ExamService examService;

    private JwtUserDetails userDetails;
    private Exam exam;

    @BeforeEach
    void setUp() {
        userDetails = new JwtUserDetails(
                UUID.randomUUID(),
                "testuser",
                List.of()
        );

        exam = Exam.builder()
                .id(UUID.randomUUID())
                .userId(userDetails.userId())
                .username(userDetails.username())
                .examType("A1")
                .bankVersion(BANK)
                .criticalQuestionId(1)
                .totalQuestions(25)
                .durationMinutes(19)
                .status(ExamStatus.IN_PROGRESS)
                .startedAt(Instant.now())
                .expiresAt(
                        Instant.now().plus(19, ChronoUnit.MINUTES)
                )
                .mode("EXAM")
                .questionIds(List.of(1, 2, 3))
                .build();
    }

    static Stream<Arguments> examCases() {
        return Stream.of("A1", "A", "B1", "B", "C1", "C", "D1", "D2", "D",
                        "BE", "C1E", "CE", "D1E", "D2E", "DE")
                .flatMap(license -> Stream.of("EXAM", "PRACTICE")
                        .map(mode -> Arguments.of(license, mode)));
    }

    @ParameterizedTest(name = "{0} / {1}")
    @MethodSource("examCases")
    void testStartExamSuccess(String license, String mode) {
        ExamMatrix.Rule rule = ExamMatrix.forClass(license);
        boolean pooled = List.of("A1", "A", "B1").contains(license);
        // Exercise both explicit settings and the web request with server defaults.
        boolean explicit = "EXAM".equals(mode);
        StartExamRequest request = new StartExamRequest(license,
                explicit ? rule.totalQuestions() : null,
                explicit ? rule.durationMinutes() : null, mode, "Test User");

        Question critical = question(1, 1, true);
        List<Question> selected = new ArrayList<>();
        selected.add(critical);

        when(questionRepository.findRandomExamCritical(BANK, license))
                .thenReturn(List.of(critical));

        when(questionRepository.findRandomExamOrdinary(
                eq(BANK), eq(license), anyInt(), anyInt()
        )).thenAnswer(invocation -> {
            int chapter = invocation.getArgument(2);
            int limit = invocation.getArgument(3);
            List<Question> chapterQuestions = new ArrayList<>();

            for (int i = 1; i <= limit; i++) {
                Question item =
                        question(chapter * 100 + i, chapter, false);
                chapterQuestions.add(item);
                selected.add(item);
            }

            return chapterQuestions;
        });

        if (pooled) {
            when(questionRepository.findRandomExamOrdinaryInChapters(
                    eq(BANK), eq(license), eq(List.of(3, 4)), eq(1)
            )).thenAnswer(invocation -> {
                int chapter = "B1".equals(license) ? 4 : 3;
                Question item = question(chapter * 100 + 1, chapter, false);
                selected.add(item);
                return List.of(item);
            });
        }

        when(examRepository.save(any(Exam.class)))
                .thenAnswer(invocation -> {
                    Exam saved = invocation.getArgument(0);
                    saved.setId(UUID.randomUUID());
                    return saved;
                });

        when(questionRepository.findAllById(anyList()))
                .thenAnswer(invocation -> selected);

        when(questionMapper.toResponse(any(Question.class)))
                .thenAnswer(invocation ->
                        responseFor(invocation.getArgument(0))
                );

        ExamSessionResponse response =
                examService.startExam(userDetails, request);

        assertNotNull(response);
        assertEquals("IN_PROGRESS", response.status());
        assertEquals(license, response.examType());
        assertEquals(mode, response.mode());
        assertEquals(rule.totalQuestions(), response.totalQuestions());
        assertEquals(rule.durationMinutes(), response.durationMinutes());
        assertEquals(rule.totalQuestions(), response.questions().size());
        assertEquals(rule.totalQuestions(), response.questions().stream()
                .map(QuestionResponse::id).distinct().count());
        assertEquals(List.of(critical.getId()), response.questions().stream()
                .filter(q -> Boolean.TRUE.equals(q.isCritical()))
                .map(QuestionResponse::id).toList());

        // ExamMatrixTest independently fixes the expected quotas for all 15 licenses.
        for (var quota : rule.ordinaryByChapter().entrySet()) {
            List<Integer> chapters = rule.chaptersFor(quota.getKey());
            long actual = response.questions().stream()
                    .filter(q -> Boolean.FALSE.equals(q.isCritical()))
                    .filter(q -> chapters.contains(q.chapter()))
                    .count();
            assertEquals(quota.getValue().longValue(), actual, license + " " + chapters);
        }
        assertNotNull(response.answers());
        assertTrue(response.answers().isEmpty());

        // Khi bài đang làm, đáp án đúng không được lộ ra.
        assertTrue(response.questions().stream()
                .allMatch(item -> item.correctAnswer() == null));

        verify(questionRepository).findRandomExamCritical(BANK, license);
        if (pooled) {
            verify(questionRepository).findRandomExamOrdinaryInChapters(
                    BANK, license, List.of(3, 4), 1);
            verify(questionRepository, never()).findRandomExamOrdinary(
                    eq(BANK), eq(license), eq(3), anyInt());
            verify(questionRepository, never()).findRandomExamOrdinary(
                    eq(BANK), eq(license), eq(4), anyInt());
        } else {
            verify(questionRepository, never()).findRandomExamOrdinaryInChapters(
                    anyString(), anyString(), anyList(), anyInt());
        }
        verify(examAnswerRepository, times(rule.totalQuestions()))
                .save(any(ExamAnswer.class));
    }

    // Guard the SQL that mocked repositories do not execute in service tests.
    @ParameterizedTest
    @ValueSource(strings = {"findRandomExamCritical", "findRandomExamOrdinary",
            "findRandomExamOrdinaryInChapters"})
    void randomQueryExcludesSoftDeletedQuestions(String methodName) {
        var method = Stream.of(QuestionRepository.class.getDeclaredMethods())
                .filter(m -> m.getName().equals(methodName))
                .findFirst().orElseThrow();
        Query query = method.getAnnotation(Query.class);
        assertNotNull(query);
        assertTrue(query.nativeQuery());
        String sql = query.value().toLowerCase(java.util.Locale.ROOT)
                .replaceAll("\\s+", " ");
        assertTrue(sql.contains("and is_active = true "), methodName);
        assertTrue(sql.contains("and deleted_at is null "), methodName);
    }

    @Test
    void testStartExamInvalidMode() {
        StartExamRequest request =
                new StartExamRequest("A1", 25, 19, "INVALID", "Test User");

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> examService.startExam(userDetails, request)
        );

        assertTrue(exception.getMessage()
                .contains("Mode must be EXAM or PRACTICE"));
    }

    @Test
    void testStartExamRejectsWrongMatrix() {
        StartExamRequest request =
                new StartExamRequest("A1", 20, 19, "EXAM", "Test User");

        assertThrows(
                BusinessException.class,
                () -> examService.startExam(userDetails, request)
        );

        verifyNoInteractions(examRepository);
    }

    @Test
    void testStartExamRejectsPausedSessionForSameLicense() {
        when(examRepository.existsByUserIdAndExamTypeAndStatusIn(
                userDetails.userId(),
                "A1",
                List.of(ExamStatus.IN_PROGRESS, ExamStatus.PAUSED)
        )).thenReturn(true);

        BusinessException error = assertThrows(
                BusinessException.class,
                () -> examService.startExam(
                        userDetails,
                        new StartExamRequest("A1", 25, 19, "EXAM", "Test User")
                )
        );

        assertEquals("ACTIVE_EXAM_EXISTS", error.getErrorCode());
        verifyNoInteractions(questionRepository);
    }

    @Test
    void testGetExamSessionSuccess() {
        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));

        ExamAnswer answer = new ExamAnswer();
        answer.setQuestionId(1);
        answer.setSelectedAnswer("A");

        when(examAnswerRepository
                .findByExamIdOrderByQuestionId(exam.getId()))
                .thenReturn(List.of(answer));
        when(questionRepository.findAllById(exam.getQuestionIds()))
                .thenReturn(questionsForExam());
        when(questionMapper.toResponse(any(Question.class)))
                .thenAnswer(invocation ->
                        responseFor(invocation.getArgument(0))
                );

        ExamSessionResponse response =
                examService.getExamSession(
                        exam.getId(),
                        userDetails.userId()
                );

        assertEquals(1, response.answeredCount());
        assertEquals("A", response.answers().get(1));
        assertEquals(1, response.answers().size());
        assertEquals("IN_PROGRESS", response.status());
        assertEquals(3, response.questions().size());

        // Khôi phục lựa chọn đã gửi nhưng vẫn giấu đáp án đúng khi đang thi.
        assertTrue(response.questions().stream()
                .allMatch(item -> item.correctAnswer() == null));
    }

    @Test
    void testGetExamSessionTimeout() {
        exam.setExpiresAt(
                Instant.now().minus(1, ChronoUnit.MINUTES)
        );

        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));
        when(examAnswerRepository
                .findByExamIdOrderByQuestionId(exam.getId()))
                .thenReturn(List.of());
        when(questionRepository.findAllById(exam.getQuestionIds()))
                .thenReturn(questionsForExam());
        when(questionMapper.toResponse(any(Question.class)))
                .thenAnswer(invocation ->
                        responseFor(invocation.getArgument(0))
                );

        ExamSessionResponse response =
                examService.getExamSession(
                        exam.getId(),
                        userDetails.userId()
                );

        assertEquals("TIMEOUT", response.status());
        assertEquals("A", response.questions().get(0).correctAnswer());
        verify(examRepository).save(exam);
        verify(examProgressReceiptService).record(
                eq(exam), eq(List.of()), eq(false)
        );
        verify(practiceResultEventPublisher).publishExamResult(exam, false);
        verify(learningProgressEventPublisher).publishTheoryExamAttempt(exam, List.of());
    }

    @Test
    void testPauseFreezesTimerKeepsAnswersAndHidesSolutions() {
        exam.setMode("PRACTICE");
        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));

        ExamAnswer answer = new ExamAnswer();
        answer.setQuestionId(1);
        answer.setSelectedAnswer("B");

        when(examAnswerRepository.findByExamIdOrderByQuestionId(exam.getId()))
                .thenReturn(List.of(answer));
        List<Question> questions = questionsForExam();
        questions.get(0).setExplanation("Secret explanation");
        when(questionRepository.findAllById(exam.getQuestionIds()))
                .thenReturn(questions);
        when(questionMapper.toResponse(any(Question.class)))
                .thenAnswer(invocation -> responseFor(invocation.getArgument(0)));

        ExamSessionResponse paused = examService.pauseExam(
                exam.getId(), userDetails.userId(), 2
        );

        assertEquals("PAUSED", paused.status());
        assertNull(paused.expiresAt());
        assertNotNull(exam.getPausedAt());
        assertTrue(paused.remainingTimeMs() > 0);
        assertEquals(2, paused.currentQuestionId());
        assertEquals("B", paused.answers().get(1));
        assertEquals(1, paused.answeredCount());
        assertTrue(paused.questions().stream().allMatch(
                question -> question.correctAnswer() == null
                        && question.explanation() == null
        ));

        ExamSessionResponse afterReload = examService.getExamSession(
                exam.getId(), userDetails.userId()
        );
        assertEquals(paused.remainingTimeMs(), afterReload.remainingTimeMs());
        assertEquals(ExamStatus.PAUSED, exam.getStatus());
        verify(examRepository).save(exam);
    }

    @Test
    void testPauseRejectsQuestionOutsideExam() {
        exam.setMode("PRACTICE");
        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));

        BusinessException error = assertThrows(
                BusinessException.class,
                () -> examService.pauseExam(
                        exam.getId(), userDetails.userId(), 99
                )
        );

        assertEquals("INVALID_EXAM_QUESTION", error.getErrorCode());
        assertEquals(ExamStatus.IN_PROGRESS, exam.getStatus());
        verify(examRepository, never()).save(any(Exam.class));
    }

    @Test
    void testPauseAfterDeadlineTimesOut() {
        exam.setExpiresAt(Instant.now().minusSeconds(1));

        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));
        when(examAnswerRepository.findByExamIdOrderByQuestionId(exam.getId()))
                .thenReturn(List.of());
        when(questionRepository.findAllById(exam.getQuestionIds()))
                .thenReturn(questionsForExam());
        when(questionMapper.toResponse(any(Question.class)))
                .thenAnswer(invocation -> responseFor(invocation.getArgument(0)));

        ExamSessionResponse response = examService.pauseExam(
                exam.getId(), userDetails.userId(), 2
        );

        assertEquals("TIMEOUT", response.status());
        assertEquals(0L, response.remainingTimeMs());
        assertNull(exam.getPausedAt());
        assertEquals(ExamStatus.TIMEOUT, exam.getStatus());
        verify(examRepository).save(exam);
    }

    @Test
    void testResumeRestoresExactRemainingTimeAndCursor() {
        exam.setStatus(ExamStatus.PAUSED);
        exam.setExpiresAt(null);
        exam.setPausedAt(Instant.now().minus(10, ChronoUnit.MINUTES));
        exam.setRemainingTimeMs(90_000L);
        exam.setCurrentQuestionId(2);

        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));
        when(examAnswerRepository.findByExamIdOrderByQuestionId(exam.getId()))
                .thenReturn(List.of());
        when(questionRepository.findAllById(exam.getQuestionIds()))
                .thenReturn(questionsForExam());
        when(questionMapper.toResponse(any(Question.class)))
                .thenAnswer(invocation -> responseFor(invocation.getArgument(0)));

        Instant before = Instant.now();
        ExamSessionResponse resumed = examService.resumeExam(
                exam.getId(), userDetails.userId()
        );
        Instant after = Instant.now();

        assertEquals("IN_PROGRESS", resumed.status());
        assertEquals(2, resumed.currentQuestionId());
        assertFalse(exam.getExpiresAt().isBefore(before.plusMillis(90_000)));
        assertFalse(exam.getExpiresAt().isAfter(after.plusMillis(90_000)));
        assertNull(exam.getRemainingTimeMs());
        assertNull(exam.getPausedAt());
        assertTrue(resumed.remainingTimeMs() > 0);
        assertTrue(resumed.remainingTimeMs() <= 90_000);
        assertTrue(resumed.questions().stream().allMatch(
                question -> question.correctAnswer() == null
        ));
        verify(examRepository).save(exam);
    }

    @Test
    void testPausedSessionRejectsAnswerFinishAndResult() {
        exam.setStatus(ExamStatus.PAUSED);
        exam.setExpiresAt(null);
        exam.setRemainingTimeMs(90_000L);
        exam.setPausedAt(Instant.now());

        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));

        BusinessException answer = assertThrows(
                BusinessException.class,
                () -> examService.submitAnswer(
                        exam.getId(), userDetails.userId(),
                        new SubmitAnswerRequest("1", "A")
                )
        );
        BusinessException finish = assertThrows(
                BusinessException.class,
                () -> examService.finishExam(
                        exam.getId(), userDetails.userId()
                )
        );
        BusinessException result = assertThrows(
                BusinessException.class,
                () -> examService.getExamResult(
                        exam.getId(), userDetails.userId()
                )
        );

        assertEquals("EXAM_PAUSED", answer.getErrorCode());
        assertEquals("EXAM_PAUSED", finish.getErrorCode());
        assertEquals("EXAM_PAUSED", result.getErrorCode());
        verifyNoInteractions(examAnswerRepository);
        verify(examRepository, never()).save(any(Exam.class));
    }

    @Test
    void testSubmitAnswerSuccess() {
        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));

        ExamAnswer answer = new ExamAnswer();
        answer.setQuestionId(1);

        when(examAnswerRepository
                .findByExamIdOrderByQuestionId(exam.getId()))
                .thenReturn(List.of(answer));

        Question question = question(1, 1, true);
        question.setCorrectAnswer("B");
        when(questionRepository.findById(1))
                .thenReturn(Optional.of(question));

        SubmitAnswerResponse response = examService.submitAnswer(
                exam.getId(),
                userDetails.userId(),
                new SubmitAnswerRequest("1", "B")
        );

        assertEquals("answered", response.status());
        assertTrue(answer.getIsCorrect());
        assertEquals("B", answer.getSelectedAnswer());
        assertNull(response.correctAnswer());
        verify(examAnswerRepository).save(answer);
    }

    @Test
    void testSubmitAnswerPracticeMode() {
        exam.setMode("PRACTICE");

        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));

        ExamAnswer answer = new ExamAnswer();
        answer.setQuestionId(1);
        when(examAnswerRepository
                .findByExamIdOrderByQuestionId(exam.getId()))
                .thenReturn(List.of(answer));

        Question question = question(1, 1, true);
        question.setCorrectAnswer("B");
        question.setExplanation("Explanation");
        when(questionRepository.findById(1))
                .thenReturn(Optional.of(question));

        SubmitAnswerResponse response = examService.submitAnswer(
                exam.getId(),
                userDetails.userId(),
                new SubmitAnswerRequest("1", "A")
        );

        assertFalse(response.isCorrect());
        assertEquals("B", response.correctAnswer());
        assertEquals("Explanation", response.explanation());
        verify(wrongQuestionProgressService).recordPracticeAnswer(
                same(exam), same(question), eq("A"), any(Instant.class));
    }

    @Test
    void practiceFeedbackIsFinalAndLostResponseIsSafeToReplay() {
        exam.setMode("PRACTICE");
        var answer = stubAnswerForChange();
        var first = examService.submitAnswer(exam.getId(), userDetails.userId(), new SubmitAnswerRequest("1", "A"));
        var time = answer.getAnsweredAt();
        assertFalse(first.isCorrect());
        assertEquals(first, examService.submitAnswer(exam.getId(), userDetails.userId(), new SubmitAnswerRequest("1", "A")));
        var error = assertThrows(BusinessException.class, () ->
                examService.submitAnswer(exam.getId(), userDetails.userId(), new SubmitAnswerRequest("1", "B")));
        assertEquals("PRACTICE_ANSWER_LOCKED", error.getErrorCode());
        assertEquals("A", answer.getSelectedAnswer());
        assertFalse(answer.getIsCorrect());
        assertEquals(time, answer.getAnsweredAt());
        verify(examAnswerRepository, times(1)).save(answer);
        verify(wrongQuestionProgressService, times(1)).recordPracticeAnswer(any(), any(), any(), any());
    }

    @Test
    void timedExamStillAllowsChangesWithoutRevealingAnswers() {
        exam.setMode("EXAM");
        var answer = stubAnswerForChange();
        for (var label : List.of("A", "B")) {
            var result = examService.submitAnswer(exam.getId(), userDetails.userId(), new SubmitAnswerRequest("1", label));
            assertNull(result.correctAnswer());
            assertNull(result.explanation());
            assertNull(result.isCorrect());
        }
        assertEquals("B", answer.getSelectedAnswer());
        assertTrue(answer.getIsCorrect());
        verify(examAnswerRepository, times(2)).save(answer);
        verifyNoInteractions(wrongQuestionProgressService);
    }

    private ExamAnswer stubAnswerForChange() {
        when(examRepository.findByIdAndUserIdForUpdate(exam.getId(), userDetails.userId()))
                .thenReturn(Optional.of(exam));
        var answer = ExamAnswer.builder().questionId(1).build();
        when(examAnswerRepository.findByExamIdOrderByQuestionId(exam.getId())).thenReturn(List.of(answer));
        var q = question(1, 1, true);
        q.setCorrectAnswer("B");
        when(questionRepository.findById(1)).thenReturn(Optional.of(q));
        return answer;
    }

    @Test
    void testSubmitAnswerRejectsInvalidOption() {
        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));

        ExamAnswer answer = new ExamAnswer();
        answer.setQuestionId(1);
        when(examAnswerRepository
                .findByExamIdOrderByQuestionId(exam.getId()))
                .thenReturn(List.of(answer));

        when(questionRepository.findById(1))
                .thenReturn(Optional.of(question(1, 1, true)));

        assertThrows(
                BusinessException.class,
                () -> examService.submitAnswer(
                        exam.getId(),
                        userDetails.userId(),
                        new SubmitAnswerRequest("1", "Z")
                )
        );

        assertNull(answer.getSelectedAnswer());
        verify(examAnswerRepository, never()).save(any(ExamAnswer.class));
    }

    @Test
    void testSubmitAnswerRejectsInvalidQuestionId() {
        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));

        assertThrows(
                BusinessException.class,
                () -> examService.submitAnswer(
                        exam.getId(),
                        userDetails.userId(),
                        new SubmitAnswerRequest("not-a-number", "A")
                )
        );

        verify(examAnswerRepository, never()).save(any(ExamAnswer.class));
    }

    @Test
    void testSubmitAnswerAlreadyCompleted() {
        exam.setStatus(ExamStatus.COMPLETED);

        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));

        assertThrows(
                BusinessException.class,
                () -> examService.submitAnswer(
                        exam.getId(),
                        userDetails.userId(),
                        new SubmitAnswerRequest("1", "B")
                )
        );
    }

    @Test
    void testFinishExamSuccess() {
        exam.setQuestionIds(List.of(1, 2));
        exam.setTotalQuestions(2);

        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));

        ExamAnswer answer1 = new ExamAnswer();
        answer1.setQuestionId(1);
        answer1.setSelectedAnswer("A");
        answer1.setIsCorrect(true);

        ExamAnswer answer2 = new ExamAnswer();
        answer2.setQuestionId(2);
        answer2.setSelectedAnswer("B");
        answer2.setIsCorrect(false);

        when(examAnswerRepository
                .findByExamIdOrderByQuestionId(exam.getId()))
                .thenReturn(List.of(answer1, answer2));

        when(questionRepository.findAllById(exam.getQuestionIds()))
                .thenReturn(List.of(
                        question(1, 1, true),
                        question(2, 1, false)
                ));

        ExamResultResponse response = examService.finishExam(
                exam.getId(),
                userDetails.userId()
        );

        assertEquals("COMPLETED", response.status());
        assertEquals(1, response.correctCount());
        assertEquals(1, response.wrongCount());
        assertEquals(1, response.answeredWrongCount());
        assertEquals(0, response.unansweredCount());
        assertFalse(response.passed());
        verify(examRepository).save(exam);
        var repeated = examService.finishExam(exam.getId(), userDetails.userId());
        assertEquals(response.correctCount(), repeated.correctCount());
        verify(examProgressReceiptService).record(
                eq(exam), eq(List.of(answer1, answer2)), eq(false)
        );
        verify(learningProgressEventPublisher).publishTheoryExamAttempt(exam, List.of(answer1, answer2));
        verify(practiceResultEventPublisher).publishExamResult(exam, false);
    }

    @Test
    void testResultPreservesExamOrderAndSeparatesUnanswered() {
        List<Integer> examOrder = new ArrayList<>();
        List<ExamAnswer> answersById = new ArrayList<>();
        List<Question> questionsById = new ArrayList<>();

        for (int id = 1; id <= 25; id++) {
            examOrder.add(id);

            ExamAnswer answer = new ExamAnswer();
            answer.setQuestionId(id);
            if (id <= 4) {
                answer.setSelectedAnswer("A");
                answer.setIsCorrect(true);
            } else if (id == 5) {
                answer.setSelectedAnswer("B");
                answer.setIsCorrect(false);
            }
            answersById.add(answer);

            Question question = question(id, 1, id == 1);
            question.setExplanation("Explanation " + id);
            questionsById.add(question);
        }

        Collections.reverse(examOrder);
        exam.setQuestionIds(examOrder);

        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));
        when(examAnswerRepository.findByExamIdOrderByQuestionId(exam.getId()))
                .thenReturn(answersById);
        when(questionRepository.findAllById(examOrder))
                .thenReturn(questionsById);

        ExamResultResponse finished = examService.finishExam(
                exam.getId(), userDetails.userId()
        );
        ExamResultResponse result = examService.getExamResult(
                exam.getId(), userDetails.userId()
        );

        assertEquals("COMPLETED", finished.status());
        assertEquals(4, finished.correctCount());
        assertEquals(21, finished.wrongCount());
        assertEquals(1, finished.answeredWrongCount());
        assertEquals(20, finished.unansweredCount());
        assertEquals(examOrder, finished.answers().stream()
                .map(detail -> (Integer) detail.get("questionId"))
                .toList());

        List<Integer> resultOrder = result.answers().stream()
                .map(detail -> (Integer) detail.get("questionId"))
                .toList();

        assertEquals(examOrder, resultOrder);
        assertEquals(4, result.correctCount());
        assertEquals(21, result.wrongCount());
        assertEquals(1, result.answeredWrongCount());
        assertEquals(20, result.unansweredCount());
        assertEquals(25, result.correctCount()
                + result.answeredWrongCount() + result.unansweredCount());
        assertEquals("A", result.answers().get(24).get("correctAnswer"));
        assertEquals("Explanation 1", result.answers().get(24).get("explanation"));
        assertEquals("", result.answers().get(0).get("selectedAnswer"));
        verify(examRepository).save(exam);
    }

    @Test
    void testGetResultRejectsInProgress() {
        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));

        assertThrows(
                BusinessException.class,
                () -> examService.getExamResult(
                        exam.getId(), userDetails.userId()
                )
        );

        verifyNoInteractions(examAnswerRepository, questionRepository);
    }

    @Test
    void testCriticalWrongFailsDespiteEnoughCorrectAnswers() {
        List<Integer> ids = new ArrayList<>();
        List<ExamAnswer> answers = new ArrayList<>();
        List<Question> questions = new ArrayList<>();

        for (int id = 1; id <= 25; id++) {
            ids.add(id);
            ExamAnswer answer = new ExamAnswer();
            answer.setQuestionId(id);
            answer.setSelectedAnswer(id == 1 ? "B" : "A");
            answer.setIsCorrect(id != 1);
            answers.add(answer);
            questions.add(question(id, 1, id == 1));
        }

        exam.setQuestionIds(ids);
        exam.setStatus(ExamStatus.COMPLETED);
        exam.setCorrectCount(24);
        exam.setWrongCount(1);
        exam.setScore(96);
        exam.setCompletedAt(Instant.now());

        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));
        when(examAnswerRepository.findByExamIdOrderByQuestionId(exam.getId()))
                .thenReturn(answers);
        when(questionRepository.findAllById(ids))
                .thenReturn(questions);

        ExamResultResponse result = examService.getExamResult(
                exam.getId(), userDetails.userId()
        );

        assertFalse(result.passed());
        assertEquals(24, result.correctCount());
        assertEquals(1, result.answeredWrongCount());
        assertEquals(0, result.unansweredCount());
        assertEquals(true, result.answers().get(0).get("isCritical"));
        assertEquals(false, result.answers().get(0).get("isCorrect"));
    }

    @Test
    void testTimeoutResultRevealsAnswerAndExplanation() {
        exam.setQuestionIds(List.of(1));
        exam.setTotalQuestions(1);
        exam.setStatus(ExamStatus.TIMEOUT);
        exam.setCorrectCount(0);
        exam.setWrongCount(1);
        exam.setScore(0);
        exam.setCompletedAt(Instant.now());

        ExamAnswer answer = new ExamAnswer();
        answer.setQuestionId(1);

        Question question = question(1, 1, true);
        question.setExplanation("Explanation after timeout");

        when(examRepository.findByIdAndUserIdForUpdate(
                exam.getId(), userDetails.userId()
        )).thenReturn(Optional.of(exam));
        when(examAnswerRepository.findByExamIdOrderByQuestionId(exam.getId()))
                .thenReturn(List.of(answer));
        when(questionRepository.findAllById(exam.getQuestionIds()))
                .thenReturn(List.of(question));

        ExamResultResponse result = examService.getExamResult(
                exam.getId(), userDetails.userId()
        );

        assertEquals("TIMEOUT", result.status());
        assertEquals(1, result.unansweredCount());
        assertEquals("A", result.answers().get(0).get("correctAnswer"));
        assertEquals("Explanation after timeout",
                result.answers().get(0).get("explanation"));
    }

    @Test
    void testGetExamHistory() {
        Page<Exam> page = new PageImpl<>(List.of(exam));

        when(examRepository.findByUserIdOrderByStartedAtDesc(
                eq(userDetails.userId()),
                any(PageRequest.class)
        )).thenReturn(page);

        when(examMapper.toHistoryResponse(exam))
                .thenReturn(new ExamHistoryResponse(
                        exam.getId(),
                        "A1",
                        "IN_PROGRESS",
                        25,
                        0,
                        0,
                        null,
                        null,
                        "EXAM",
                        19,
                        exam.getStartedAt(),
                        null
                ));

        Page<ExamHistoryResponse> history =
                examService.getExamHistory(
                        userDetails.userId(),
                        PageRequest.of(0, 10)
                );

        assertEquals(1, history.getTotalElements());
        assertEquals("A1", history.getContent().get(0).examType());
    }

    @Test
    void testGetLeaderboard() {
        Exam secondUser = new Exam();
        secondUser.setUserId(UUID.randomUUID());
        secondUser.setUsername("user2");
        secondUser.setScore(100);

        when(examRepository.findLeaderboard(
                any(), any(), any(), any(), any()
        )).thenReturn(List.of(exam, exam, secondUser));

        List<ExamService.LeaderboardEntry> leaderboard =
                examService.getLeaderboard(null, "week");

        assertEquals(2, leaderboard.size());
    }

    @Test
    void testAutoFinishExpiredExams() {
        exam.setExpiresAt(
                Instant.now().minus(1, ChronoUnit.MINUTES)
        );

        when(examRepository.findByStatusAndExpiresAtBefore(
                eq(ExamStatus.IN_PROGRESS),
                any(Instant.class)
        )).thenReturn(List.of(exam));

        ExamAnswer answer = new ExamAnswer();
        answer.setQuestionId(1);
        answer.setIsCorrect(true);

        when(examAnswerRepository
                .findByExamIdOrderByQuestionId(exam.getId()))
                .thenReturn(List.of(answer));

        examService.autoFinishExpiredExams();

        assertEquals(ExamStatus.TIMEOUT, exam.getStatus());
        verify(examRepository).save(exam);
    }

    @Test
    void testPauseRejectsStrictExamMode() {
        exam.setMode("EXAM");
        when(examRepository.findByIdAndUserIdForUpdate(exam.getId(), userDetails.userId()))
                .thenReturn(Optional.of(exam));

        BusinessException error = assertThrows(
                BusinessException.class,
                () -> examService.pauseExam(exam.getId(), userDetails.userId(), 1)
        );

        assertEquals("EXAM_PAUSE_NOT_ALLOWED", error.getErrorCode());
        assertEquals(ExamStatus.IN_PROGRESS, exam.getStatus());
        verify(examRepository, never()).save(any(Exam.class));
    }

    @Test
    void testRecordViolationWarnsThenAutoSubmitsAtLimit() {
        exam.setMode("EXAM");
        exam.setTotalQuestions(3);
        exam.setTabSwitchCount(0);
        when(examRepository.findByIdAndUserIdForUpdate(exam.getId(), userDetails.userId()))
                .thenReturn(Optional.of(exam));
        ExamAnswer a1 = new ExamAnswer();
        a1.setQuestionId(1);
        a1.setSelectedAnswer("A");
        a1.setIsCorrect(true);
        ExamAnswer a2 = new ExamAnswer();
        a2.setQuestionId(2);
        ExamAnswer a3 = new ExamAnswer();
        a3.setQuestionId(3);
        when(examAnswerRepository.findByExamIdOrderByQuestionId(exam.getId()))
                .thenReturn(List.of(a1, a2, a3));
        when(questionRepository.findAllById(exam.getQuestionIds()))
                .thenReturn(questionsForExam());

        var v1 = examService.recordViolation(exam.getId(), userDetails.userId(), "TAB_SWITCH");
        assertFalse(v1.autoSubmitted());
        assertEquals(1, v1.tabSwitchCount());
        assertEquals(3, v1.maxTabSwitchCount());
        assertEquals("IN_PROGRESS", v1.status());

        var v2 = examService.recordViolation(exam.getId(), userDetails.userId(), "TAB_SWITCH");
        assertFalse(v2.autoSubmitted());
        assertEquals(2, v2.tabSwitchCount());

        var v3 = examService.recordViolation(exam.getId(), userDetails.userId(), "TAB_SWITCH");
        assertTrue(v3.autoSubmitted());
        assertEquals(3, v3.tabSwitchCount());
        assertEquals("COMPLETED", v3.status());
        assertEquals("TAB_SWITCH_LIMIT", v3.violationReason());
        assertEquals(ExamStatus.COMPLETED, exam.getStatus());
        verify(practiceResultEventPublisher).publishExamResult(eq(exam), anyBoolean());
    }

    private static Question question(
            int id,
            int chapter,
            boolean critical
    ) {
        Question item = new Question();
        item.setId(id);
        item.setChapter(chapter);
        item.setQuestionText("Question " + id);
        item.setOptions(
                "[{\"label\":\"A\",\"text\":\"Option A\"},"
                        + "{\"label\":\"B\",\"text\":\"Option B\"}]"
        );
        item.setCorrectAnswer("A");
        item.setIsCritical(critical);
        return item;
    }

    private static List<Question> questionsForExam() {
        return List.of(
                question(1, 1, true),
                question(2, 1, false),
                question(3, 1, false)
        );
    }

    private static QuestionResponse responseFor(Question question) {
        return new QuestionResponse(
                question.getId(),
                question.getChapter(),
                question.getQuestionText(),
                question.getOptions(),
                question.getIsCritical(),
                null,
                null,
                question.getCorrectAnswer(),
                question.getExplanation()
        );
    }
}