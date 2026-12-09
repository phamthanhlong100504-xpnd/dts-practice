package com.dts.practice.service;

import com.dts.practice.client.ProgressSyncClient;
import com.dts.practice.dto.request.SubmitCriticalAnswerRequest;
import com.dts.practice.dto.response.CriticalAnswerResponse;
import com.dts.practice.dto.response.WrongReviewAnswerResponse;
import com.dts.practice.dto.response.WrongReviewSessionResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SingleTableReviewSessionTest {

    @Mock
    private JdbcTemplate jdbcTemplate;
    @Mock
    private WrongQuestionProgressService wrongQuestionProgressService;
    @Mock
    private WrongReviewSessionService wrongReviewSessionService;
    @Mock
    private ProgressSyncClient progressSyncClient;

    private ObjectMapper objectMapper;
    private WrongReviewInteractionService wrongInteractionService;
    private WrongReviewFinishService wrongFinishService;
    private CriticalAnswerService criticalAnswerService;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        wrongInteractionService = new WrongReviewInteractionService(
                jdbcTemplate, objectMapper, wrongQuestionProgressService, wrongReviewSessionService
        );
        wrongFinishService = new WrongReviewFinishService(
                jdbcTemplate, objectMapper, wrongQuestionProgressService, wrongReviewSessionService
        );
        criticalAnswerService = new CriticalAnswerService(
                jdbcTemplate, objectMapper, progressSyncClient
        );
    }

    @Test
    void jsonSupportRoundTripsPostgresOffsetTimestampsAndIds() {
        String pgJson = """
                {"101":{"selectedAnswer":"B","isCorrect":true,"answeredAt":"2026-12-09T15:30:00.123456+00:00"}}
                """;
        Map<Integer, ReviewSessionJsonSupport.StoredAnswer> parsed =
                ReviewSessionJsonSupport.parseAnswers(objectMapper, pgJson);

        assertThat(parsed).containsKey(101);
        assertThat(parsed.get(101).selectedAnswer()).isEqualTo("B");
        assertThat(parsed.get(101).isCorrect()).isTrue();
        assertThat(parsed.get(101).answeredAt()).isEqualTo(Instant.parse("2026-12-09T15:30:00.123456Z"));

        List<Integer> ids = ReviewSessionJsonSupport.parseIdList(objectMapper, "[101, 205, 309]");
        assertThat(ids).containsExactly(101, 205, 309);
    }

    @Test
    @SuppressWarnings("unchecked")
    void wrongSubmitAnswerUpdatesInlineJsonAndSyncsProgressImmediately() {
        UUID sessionId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-09T15:35:00Z");

        when(jdbcTemplate.query(
                contains("FROM wrong_question_review_sessions"),
                any(RowMapper.class),
                eq(sessionId),
                eq(userId)
        )).thenAnswer(inv -> {
            RowMapper<?> mapper = inv.getArgument(1);
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getString("license_class")).thenReturn("B");
            when(rs.getString("bank_version")).thenReturn(CurrentQuestionBank.currentVersion());
            when(rs.getString("status")).thenReturn("IN_PROGRESS");
            when(rs.getInt("current_question_id")).thenReturn(15);
            when(rs.getString("question_ids_json")).thenReturn("[15, 22]");
            when(rs.getString("answers_json")).thenReturn("{}");
            return List.of(mapper.mapRow(rs, 0));
        });

        when(jdbcTemplate.query(
                contains("FROM questions q"),
                any(RowMapper.class),
                eq("A"),
                eq(15),
                eq(CurrentQuestionBank.currentVersion()),
                eq("B")
        )).thenAnswer(inv -> {
            RowMapper<?> mapper = inv.getArgument(1);
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getString("correct_answer")).thenReturn("A");
            when(rs.getString("explanation")).thenReturn("Dung");
            when(rs.getBoolean("valid_option")).thenReturn(true);
            return List.of(mapper.mapRow(rs, 0));
        });

        when(jdbcTemplate.queryForObject("SELECT clock_timestamp()", Timestamp.class))
                .thenReturn(Timestamp.from(now));

        WrongReviewAnswerResponse response =
                wrongInteractionService.submitAnswer(sessionId, userId, 15, "a");

        assertThat(response.isCorrect()).isTrue();
        assertThat(response.selectedAnswer()).isEqualTo("A");

        ArgumentCaptor<String> jsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).update(
                contains("UPDATE wrong_question_review_sessions"),
                jsonCaptor.capture(),
                eq(sessionId),
                eq(userId)
        );
        Map<Integer, ReviewSessionJsonSupport.StoredAnswer> saved =
                ReviewSessionJsonSupport.parseAnswers(objectMapper, jsonCaptor.getValue());
        assertThat(saved).containsKey(15);
        assertThat(saved.get(15).selectedAnswer()).isEqualTo("A");
        assertThat(saved.get(15).isCorrect()).isTrue();

        verify(wrongQuestionProgressService).recordAnswer(
                userId, "B", CurrentQuestionBank.currentVersion(), 15, "A", now
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void wrongFinishComputesCountsFromInlineJsonAnswers() {
        UUID sessionId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        String answersJson = """
                {
                  "15": {"selectedAnswer":"A","isCorrect":true,"answeredAt":"2026-12-09T15:35:00Z"},
                  "22": {"selectedAnswer":"C","isCorrect":false,"answeredAt":"2026-12-09T15:36:00Z"}
                }
                """;

        when(jdbcTemplate.query(
                contains("FROM wrong_question_review_sessions"),
                any(RowMapper.class),
                eq(sessionId),
                eq(userId)
        )).thenAnswer(inv -> {
            RowMapper<?> mapper = inv.getArgument(1);
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getString("license_class")).thenReturn("B");
            when(rs.getString("bank_version")).thenReturn(CurrentQuestionBank.currentVersion());
            when(rs.getString("status")).thenReturn("IN_PROGRESS");
            when(rs.getInt("total_questions")).thenReturn(3);
            when(rs.getString("answers_json")).thenReturn(answersJson);
            return List.of(mapper.mapRow(rs, 0));
        });

        when(wrongQuestionProgressService.countNeedsReview(
                userId, "B", CurrentQuestionBank.currentVersion()
        )).thenReturn(1L);

        when(jdbcTemplate.update(
                contains("SET status = 'COMPLETED'"),
                eq(2), eq(1), eq(1), eq(1), eq(1),
                any(Timestamp.class),
                eq(sessionId),
                eq(userId)
        )).thenReturn(1);

        WrongReviewSessionResponse expected = mock(WrongReviewSessionResponse.class);
        when(wrongReviewSessionService.get(sessionId, userId)).thenReturn(expected);

        WrongReviewSessionResponse actual = wrongFinishService.finish(sessionId, userId);
        assertThat(actual).isSameAs(expected);
    }

    @Test
    @SuppressWarnings("unchecked")
    void criticalSubmitAnswerPassesRealChapterAndAnswerDetailsToProgressSync() {
        UUID sessionId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-09T15:40:00Z");

        when(jdbcTemplate.query(
                contains("FROM critical_question_sessions"),
                any(RowMapper.class),
                eq(sessionId),
                eq(userId)
        )).thenAnswer(inv -> {
            RowMapper<?> mapper = inv.getArgument(1);
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getString("license_class")).thenReturn("B");
            when(rs.getString("bank_version")).thenReturn(CurrentQuestionBank.currentVersion());
            when(rs.getString("status")).thenReturn("IN_PROGRESS");
            when(rs.getString("initial_learned_ids_json")).thenReturn("[]");
            when(rs.getString("answers_json")).thenReturn("{}");
            return List.of(mapper.mapRow(rs, 0));
        });

        when(jdbcTemplate.query(
                contains("FROM questions q"),
                any(RowMapper.class),
                eq("B"),
                eq(501),
                eq(CurrentQuestionBank.currentVersion()),
                eq("B"),
                eq("B")
        )).thenAnswer(inv -> {
            RowMapper<?> mapper = inv.getArgument(1);
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getInt("chapter")).thenReturn(6);
            when(rs.getString("correct_answer")).thenReturn("B");
            when(rs.getString("explanation")).thenReturn("Sa hinh");
            when(rs.getBoolean("valid_option")).thenReturn(true);
            return List.of(mapper.mapRow(rs, 0));
        });

        when(jdbcTemplate.queryForObject("SELECT clock_timestamp()", Timestamp.class))
                .thenReturn(Timestamp.from(now));

        when(jdbcTemplate.queryForList(
                anyString(),
                eq(Integer.class),
                eq(CurrentQuestionBank.currentVersion()),
                eq("B")
        )).thenReturn(List.of(501, 502));

        CriticalAnswerResponse response = criticalAnswerService.submitAnswer(
                userId,
                new SubmitCriticalAnswerRequest("B", sessionId, 501, "b")
        );

        assertThat(response.isCorrect()).isTrue();
        verify(progressSyncClient).syncQuestionProgress(
                userId,
                "B",
                CurrentQuestionBank.currentVersion(),
                501,
                6,
                true,
                "CRITICAL",
                true,
                null,
                now,
                "B",
                true
        );
    }
}
