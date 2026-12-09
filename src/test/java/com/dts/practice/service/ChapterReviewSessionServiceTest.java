package com.dts.practice.service;

import com.dts.practice.client.ChapterOverviewSyncDto;
import com.dts.practice.client.ProgressSyncClient;
import com.dts.practice.dto.response.ChapterReviewSessionResponse;
import com.dts.practice.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ChapterReviewSessionServiceTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private ProgressSyncClient progressSyncClient;

    private ChapterReviewSessionService service;

    @BeforeEach
    void setUp() {
        service = new ChapterReviewSessionService(jdbcTemplate, new ObjectMapper(), progressSyncClient);
    }

    @Test
    void startCreatesReviewSessionWhenProgressServiceReportsCompleted() {
        UUID userId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        when(jdbcTemplate.query(contains("FROM chapter_review_sessions"), any(RowMapper.class),
                eq(userId), eq("B"), anyString(), eq(3)))
                .thenReturn(List.of());

        when(jdbcTemplate.query(contains("FROM questions q"), any(RowMapper.class),
                anyString(), eq(3), eq("B")))
                .thenAnswer(inv -> {
                    RowMapper<?> mapper = inv.getArgument(1);
                    var rs = mock(java.sql.ResultSet.class);
                    when(rs.getInt("id")).thenReturn(101);
                    return List.of(mapper.mapRow(rs, 0));
                });

        when(progressSyncClient.getChapterOverview(userId, "B"))
                .thenReturn(new ChapterOverviewSyncDto(
                        "B", "dts-2026-600-v1", 600, 15,
                        List.of(new ChapterOverviewSyncDto.ChapterItemSyncDto(3, 15, 15, "COMPLETED"))
                ));

        when(jdbcTemplate.queryForObject(contains("INSERT INTO chapter_review_sessions"), any(RowMapper.class),
                eq(userId), eq("B"), anyString(), eq(3), eq(101), eq(1)))
                .thenReturn(sessionId);

        when(jdbcTemplate.query(contains("FROM chapter_review_sessions"), any(RowMapper.class),
                eq(sessionId), eq(userId), eq(3)))
                .thenAnswer(inv -> {
                    RowMapper<?> mapper = inv.getArgument(1);
                    var rs = mock(java.sql.ResultSet.class);
                    when(rs.getObject("id", UUID.class)).thenReturn(sessionId);
                    when(rs.getString("license_class")).thenReturn("B");
                    when(rs.getString("bank_version")).thenReturn("dts-2026-600-v1");
                    when(rs.getInt("chapter_id")).thenReturn(3);
                    when(rs.getString("status")).thenReturn("IN_PROGRESS");
                    when(rs.getInt("current_question_id")).thenReturn(101);
                    when(rs.getInt("total_questions")).thenReturn(1);
                    when(rs.getTimestamp("started_at")).thenReturn(Timestamp.from(Instant.now()));
                    when(rs.getTimestamp("completed_at")).thenReturn(null);
                    return List.of(mapper.mapRow(rs, 0));
                });

        when(progressSyncClient.getBookmarks(userId, "B")).thenReturn(Set.of(101));

        when(jdbcTemplate.query(contains("FROM chapter_review_session_questions"), any(RowMapper.class),
                eq("B"), eq(sessionId), anyString(), eq(3), eq("B")))
                .thenAnswer(inv -> {
                    RowMapper<?> mapper = inv.getArgument(1);
                    var rs = mock(java.sql.ResultSet.class);
                    when(rs.getInt("question_id")).thenReturn(101);
                    when(rs.getInt("question_order")).thenReturn(1);
                    when(rs.getString("question_text")).thenReturn("Câu hỏi test");
                    when(rs.getString("options")).thenReturn("[]");
                    when(rs.getBoolean("critical_for_license")).thenReturn(false);
                    when(rs.getString("image_url")).thenReturn(null);
                    when(rs.getObject("media_file_id", UUID.class)).thenReturn(null);
                    return List.of(mapper.mapRow(rs, 0));
                });

        ChapterReviewSessionResponse res = service.start(userId, 3, "B");
        assertEquals(sessionId, res.reviewSessionId());
        assertEquals(1, res.totalQuestions());
        assertTrue(res.questions().get(0).bookmarked());
        verify(jdbcTemplate, never()).queryForObject(contains("chapter_question_progress"), any(Class.class), any(Object[].class));
    }

    @Test
    void startRejectsIncompleteChapterFromProgressOverview() {
        UUID userId = UUID.randomUUID();
        when(jdbcTemplate.query(contains("FROM chapter_review_sessions"), any(RowMapper.class),
                eq(userId), eq("B"), anyString(), eq(3)))
                .thenReturn(List.of());
        when(jdbcTemplate.query(contains("FROM questions q"), any(RowMapper.class),
                anyString(), eq(3), eq("B")))
                .thenReturn(List.of(new Object()));
        when(progressSyncClient.getChapterOverview(userId, "B"))
                .thenReturn(new ChapterOverviewSyncDto(
                        "B", "dts-2026-600-v1", 600, 10,
                        List.of(new ChapterOverviewSyncDto.ChapterItemSyncDto(3, 15, 14, "IN_PROGRESS"))
                ));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.start(userId, 3, "B"));
        assertEquals("CHAPTER_LEARNING_INCOMPLETE", ex.getErrorCode());
    }

    @Test
    void getHydratesBookmarksViaProgressSyncClient() {
        UUID userId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        when(jdbcTemplate.query(contains("FROM chapter_review_sessions"), any(RowMapper.class),
                eq(sessionId), eq(userId), eq(3)))
                .thenAnswer(inv -> {
                    RowMapper<?> mapper = inv.getArgument(1);
                    var rs = mock(java.sql.ResultSet.class);
                    when(rs.getObject("id", UUID.class)).thenReturn(sessionId);
                    when(rs.getString("license_class")).thenReturn("B");
                    when(rs.getString("bank_version")).thenReturn("dts-2026-600-v1");
                    when(rs.getInt("chapter_id")).thenReturn(3);
                    when(rs.getString("status")).thenReturn("IN_PROGRESS");
                    when(rs.getInt("current_question_id")).thenReturn(101);
                    when(rs.getInt("total_questions")).thenReturn(1);
                    when(rs.getTimestamp("started_at")).thenReturn(Timestamp.from(Instant.now()));
                    when(rs.getTimestamp("completed_at")).thenReturn(null);
                    return List.of(mapper.mapRow(rs, 0));
                });

        when(progressSyncClient.getBookmarks(userId, "B")).thenReturn(Set.of(101));

        when(jdbcTemplate.query(contains("FROM chapter_review_session_questions"), any(RowMapper.class),
                eq("B"), eq(sessionId), eq("dts-2026-600-v1"), eq(3), eq("B")))
                .thenAnswer(inv -> {
                    RowMapper<?> mapper = inv.getArgument(1);
                    var rs = mock(java.sql.ResultSet.class);
                    when(rs.getInt("question_id")).thenReturn(101);
                    when(rs.getInt("question_order")).thenReturn(1);
                    when(rs.getString("question_text")).thenReturn("Câu hỏi test");
                    when(rs.getString("options")).thenReturn("[]");
                    when(rs.getBoolean("critical_for_license")).thenReturn(false);
                    when(rs.getString("image_url")).thenReturn(null);
                    when(rs.getObject("media_file_id", UUID.class)).thenReturn(null);
                    return List.of(mapper.mapRow(rs, 0));
                });

        ChapterReviewSessionResponse res = service.get(sessionId, userId, 3);
        assertEquals(1, res.questions().size());
        assertTrue(res.questions().get(0).bookmarked());
        verify(progressSyncClient).getBookmarks(userId, "B");
    }
}
