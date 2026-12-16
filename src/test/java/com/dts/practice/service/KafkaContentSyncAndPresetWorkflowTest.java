package com.dts.practice.service;

import com.dts.practice.adminpresets.AdminPresetModels.ChapterPickItem;
import com.dts.practice.adminpresets.AdminPresetModels.PickRandomRequest;
import com.dts.practice.adminpresets.AdminPresetService;
import com.dts.practice.dto.event.TheoryContentSyncEvent;
import com.dts.practice.entity.PresetExamSet;
import com.dts.practice.entity.PresetExamSetQuestion;
import com.dts.practice.entity.Question;
import com.dts.practice.enums.PresetExamSetStatus;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.repository.PresetExamSetQuestionRepository;
import com.dts.practice.repository.PresetExamSetRepository;
import com.dts.practice.repository.QuestionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class KafkaContentSyncAndPresetWorkflowTest {

    private static final String BANK = CurrentQuestionBank.currentVersion();

    @Mock private ContentBuilderQuestionClient client;
    @Mock private QuestionRepository questionRepository;
    @Mock private PresetExamSetRepository presetExamSetRepository;
    @Mock private JdbcTemplate jdbcTemplate;
    @Mock private CacheManager cacheManager;

    private ContentBuilderQuestionSyncService syncService;
    private PresetExamSetValidator validator;

    @BeforeEach
    void setUp() {
        validator = new PresetExamSetValidator(mock(PresetExamSetQuestionRepository.class), questionRepository);
        syncService = new ContentBuilderQuestionSyncService(
                client,
                questionRepository,
                presetExamSetRepository,
                validator,
                jdbcTemplate,
                new ObjectMapper(),
                cacheManager
        );
    }

    @AfterEach
    void resetBankVersion() {
        CurrentQuestionBank.setCurrentVersion(CurrentQuestionBank.DEFAULT_VERSION);
    }

    @Test
    void kafkaQuestionRevisionWhenReferencedArchivesOldInsertsV2AndLinksReplacement() {
        UUID v1CbId = UUID.randomUUID();
        UUID v2CbId = UUID.randomUUID();
        UUID chapterId = UUID.randomUUID();

        Question v1 = Question.builder()
                .id(42)
                .chapter(1)
                .sourceQuestionId(42)
                .bankVersion(BANK)
                .contentBuilderQuestionId(v1CbId)
                .applicableLicenses(List.of("A", "B"))
                .criticalLicenses(List.of())
                .isCritical(false)
                .isActive(true)
                .questionVersion(1)
                .build();

        when(questionRepository.findByContentBuilderQuestionId(v2CbId)).thenReturn(Optional.empty());
        when(questionRepository.findByContentBuilderQuestionId(v1CbId)).thenReturn(Optional.of(v1));
        when(jdbcTemplate.queryForObject(contains("EXISTS(SELECT 1 FROM exam_answers"), eq(Boolean.class),
                any(), any(), any(), any(), any(), any(), any())).thenReturn(true);
        when(questionRepository.saveAndFlush(any(Question.class))).thenAnswer(inv -> {
            Question q = inv.getArgument(0);
            if (q.getId() == null) {
                q.setId(705);
            }
            return q;
        });

        TheoryContentSyncEvent event = new TheoryContentSyncEvent(
                UUID.randomUUID(),
                "QUESTION_PUBLISHED",
                Instant.now(),
                v2CbId,
                v1CbId,
                v1CbId,
                2,
                BANK,
                42,
                "SINGLE_CHOICE",
                "Nội dung mới v2",
                List.of(
                        new TheoryContentSyncEvent.OptionPayload("A", "Đáp án A", false, 0),
                        new TheoryContentSyncEvent.OptionPayload("B", "Đáp án B", true, 1)
                ),
                "B",
                false,
                List.of("A", "B"),
                List.of(),
                "Giải thích mới",
                null,
                chapterId,
                1,
                "Chương 1: Khái niệm",
                "PUBLISHED",
                null
        );

        syncService.handleKafkaEvent(event);

        assertFalse(v1.getIsActive());
        assertNotNull(v1.getDeletedAt());
        assertEquals(705, v1.getReplacedByQuestionId());
        verify(questionRepository).save(v1);
        verify(jdbcTemplate).update(contains("SET has_missing_questions = CASE"));
    }

    @Test
    void validatorAllowsFlexibleQuestionCountsAndBlocksInactiveUpdatingPresets() {
        PresetExamSet flexibleSet = PresetExamSet.builder()
                .id(UUID.randomUUID())
                .code("DE_CUSTOM")
                .licenseClass("A")
                .bankVersion(BANK)
                .totalQuestions(2)
                .durationMinutes(10)
                .status(PresetExamSetStatus.DRAFT)
                .build();

        Question active1 = Question.builder()
                .id(1).chapter(7).bankVersion(BANK).applicableLicenses(List.of("A"))
                .criticalLicenses(List.of()).isCritical(false).isActive(true).build();
        Question active2 = Question.builder()
                .id(2).chapter(7).bankVersion(BANK).applicableLicenses(List.of("A"))
                .criticalLicenses(List.of()).isCritical(false).isActive(true).build();

        when(questionRepository.findAllById(List.of(1, 2))).thenReturn(List.of(active1, active2));

        var validated = validator.validateDraft(flexibleSet, List.of(
                PresetExamSetQuestion.builder().presetExamSetId(flexibleSet.getId()).questionOrder(1).questionId(1).build(),
                PresetExamSetQuestion.builder().presetExamSetId(flexibleSet.getId()).questionOrder(2).questionId(2).build()
        ));
        assertEquals(2, validated.questions().size());
        assertNull(validated.criticalQuestionId());

        active2.setIsActive(false);
        BusinessException ex = assertThrows(BusinessException.class, () -> validator.validateDraft(flexibleSet, List.of(
                PresetExamSetQuestion.builder().presetExamSetId(flexibleSet.getId()).questionOrder(1).questionId(1).build(),
                PresetExamSetQuestion.builder().presetExamSetId(flexibleSet.getId()).questionOrder(2).questionId(2).build()
        )));
        assertTrue(ex.getMessage().contains("đang được cập nhật nội dung câu hỏi"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void adminPresetPickRandomSelectsRequestedCountsAndUpdatesTotalQuestions() {
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        AdminPresetService adminService = new AdminPresetService(mockJdbc, validator);
        UUID presetId = UUID.randomUUID();
        UUID chapterId = UUID.randomUUID();

        var summary = new com.dts.practice.adminpresets.AdminPresetModels.Summary(
                presetId, presetId, null, "DE_01", "Đề 1", "A", BANK, 1, 25, 19, 1, "DRAFT", 1L, "VALID", Instant.now(), true, false, false
        );

        when(mockJdbc.query(contains("FROM preset_exam_sets p WHERE p.id = ?"), any(RowMapper.class), eq(presetId)))
                .thenReturn(List.of(summary));
        when(mockJdbc.query(contains("content_builder_chapter_id = ?"), any(RowMapper.class), eq(BANK), eq(chapterId), eq("A")))
                .thenReturn(List.of(10, 11, 12, 13, 14));
        lenient().when(mockJdbc.query(contains("FROM preset_exam_set_questions pq"), any(RowMapper.class), eq("A"), eq(presetId)))
                .thenReturn(List.of());

        adminService.pickRandom(
                presetId,
                new PickRandomRequest(List.of(new ChapterPickItem(chapterId, 7, 3, false)), true, 15),
                UUID.randomUUID()
        );

        verify(mockJdbc).update("DELETE FROM preset_exam_set_questions WHERE preset_exam_set_id = ?", presetId);
        verify(mockJdbc, times(3)).update(eq("INSERT INTO preset_exam_set_questions(preset_exam_set_id, question_order, question_id) VALUES (?, ?, ?)"),
                eq(presetId), anyInt(), anyInt());
        verify(mockJdbc).update(contains("SET total_questions = ?"), eq(3), eq(presetId));
    }

    @Test
    @SuppressWarnings("unchecked")
    void cloneVersionRejectsArchivedAndOlderVersions() {
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        AdminPresetService adminService = new AdminPresetService(mockJdbc, validator);
        UUID archivedId = UUID.randomUUID();
        UUID logicalId = UUID.randomUUID();
        UUID newerId = UUID.randomUUID();

        var archivedSummary = new com.dts.practice.adminpresets.AdminPresetModels.Summary(
                archivedId, logicalId, null, "10", "Đề 10", "A1", BANK, 1, 25, 19, 10, "ARCHIVED", 1L, "ARCHIVED", Instant.now(), false, false, false
        );
        when(mockJdbc.query(contains("FROM preset_exam_sets p WHERE p.id = ?"), any(RowMapper.class), eq(archivedId)))
                .thenReturn(List.of(archivedSummary));
        lenient().when(mockJdbc.query(contains("FROM preset_exam_set_questions pq"), any(RowMapper.class), eq("A1"), eq(archivedId)))
                .thenReturn(List.of());

        BusinessException archivedEx = assertThrows(BusinessException.class,
                () -> adminService.cloneVersion(archivedId, UUID.randomUUID()));
        assertTrue(archivedEx.getMessage().contains("Chỉ dùng để xem") || archivedEx.getMessage().contains("chỉ dùng để xem"));

        var stalePublished = new com.dts.practice.adminpresets.AdminPresetModels.Summary(
                UUID.randomUUID(), logicalId, null, "10", "Đề 10", "A1", BANK, 1, 25, 19, 10, "PUBLISHED", 1L, "PUBLISHED", Instant.now(), false, false, true
        );
        when(mockJdbc.query(contains("FROM preset_exam_sets p WHERE p.id = ?"), any(RowMapper.class), eq(stalePublished.id())))
                .thenReturn(List.of(stalePublished));
        lenient().when(mockJdbc.query(contains("FROM preset_exam_set_questions pq"), any(RowMapper.class), eq("A1"), eq(stalePublished.id())))
                .thenReturn(List.of());
        when(mockJdbc.queryForList(contains("WHERE logical_set_id = ? ORDER BY version_number ASC"), eq(logicalId)))
                .thenReturn(List.of(
                        java.util.Map.of("id", stalePublished.id(), "version_number", 1, "status", "ARCHIVED"),
                        java.util.Map.of("id", newerId, "version_number", 2, "status", "DRAFT")
                ));

        BusinessException olderEx = assertThrows(BusinessException.class,
                () -> adminService.cloneVersion(stalePublished.id(), UUID.randomUUID()));
        assertTrue(olderEx.getMessage().contains("bản nháp") || olderEx.getMessage().contains("phiên bản mới nhất"));
    }

    @Test
    void officialBankVersionImportPromotesCurrentQuestionBankWithoutDeletingPresets() {
        UUID v2QuestionId = UUID.randomUUID();
        UUID v2ChapterId = UUID.randomUUID();
        when(questionRepository.findByContentBuilderQuestionId(v2QuestionId)).thenReturn(Optional.empty());
        when(questionRepository.findByBankVersionAndSourceQuestionId("dts-2026-600-v2", 1)).thenReturn(Optional.empty());
        when(questionRepository.findMaxSourceQuestionId("dts-2026-600-v2")).thenReturn(0);
        when(questionRepository.save(any(Question.class))).thenAnswer(inv -> inv.getArgument(0));

        TheoryContentSyncEvent event = new TheoryContentSyncEvent(
                UUID.randomUUID(),
                "QUESTION_PUBLISHED",
                Instant.now(),
                v2QuestionId,
                null,
                v2QuestionId,
                1,
                "dts-2026-600-v2",
                1,
                "SINGLE_CHOICE",
                "Câu hỏi ngân hàng mới v2",
                List.of(
                        new TheoryContentSyncEvent.OptionPayload("A", "Đúng", true, 0),
                        new TheoryContentSyncEvent.OptionPayload("B", "Sai", false, 1)
                ),
                "A",
                false,
                List.of("A1", "A", "B"),
                List.of(),
                "Giải thích",
                null,
                v2ChapterId,
                1,
                "Chương 1 mới",
                "PUBLISHED",
                null
        );

        syncService.handleKafkaEvent(event);

        assertEquals("dts-2026-600-v2", CurrentQuestionBank.currentVersion());
        ArgumentCaptor<Question> captor = ArgumentCaptor.forClass(Question.class);
        verify(questionRepository).save(captor.capture());
        assertEquals("dts-2026-600-v2", captor.getValue().getBankVersion());
        verify(presetExamSetRepository, never()).delete(any());
        verify(presetExamSetRepository, never()).deleteAll(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void updateDurationAllowsPublishedPresetAndRejectsArchivedOrOutOfRange() {
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        AdminPresetService adminService = new AdminPresetService(mockJdbc, validator);
        UUID publishedId = UUID.randomUUID();
        UUID archivedId = UUID.randomUUID();

        var publishedSummary = new com.dts.practice.adminpresets.AdminPresetModels.Summary(
                publishedId, publishedId, null, "DE_01", "Đề 1", "A", BANK, 1, 25, 19, 1, "PUBLISHED", 1L, "PUBLISHED", Instant.now(), false, false, true
        );
        lenient().when(mockJdbc.query(contains("FROM preset_exam_sets p WHERE p.id = ?"), any(RowMapper.class), eq(publishedId)))
                .thenReturn(List.of(publishedSummary));
        lenient().when(mockJdbc.query(contains("FROM preset_exam_set_questions pq"), any(RowMapper.class), eq("A"), eq(publishedId)))
                .thenReturn(List.of());

        adminService.updateDuration(publishedId, 25);
        verify(mockJdbc).update(contains("SET duration_minutes = ?"), eq(25), eq(publishedId));

        var archivedSummary = new com.dts.practice.adminpresets.AdminPresetModels.Summary(
                archivedId, archivedId, null, "DE_02", "Đề 2", "A", BANK, 1, 25, 19, 2, "ARCHIVED", 1L, "ARCHIVED", Instant.now(), false, false, false
        );
        lenient().when(mockJdbc.query(contains("FROM preset_exam_sets p WHERE p.id = ?"), any(RowMapper.class), eq(archivedId)))
                .thenReturn(List.of(archivedSummary));
        assertThrows(BusinessException.class, () -> adminService.updateDuration(archivedId, 25));
        assertThrows(BusinessException.class, () -> adminService.updateDuration(publishedId, 0));
    }

    @Test
    void secondaryBankImportDoesNotOverrideCurrentBankAndBankDeletedRestoresDefault() {
        CurrentQuestionBank.setCurrentVersion(BANK);
        UUID testQId = UUID.randomUUID();
        UUID testChId = UUID.randomUUID();
        when(questionRepository.findByContentBuilderQuestionId(testQId)).thenReturn(Optional.empty());
        when(questionRepository.findByBankVersionAndSourceQuestionId("dts-2026-test-30", 1)).thenReturn(Optional.empty());
        when(questionRepository.findMaxSourceQuestionId("dts-2026-test-30")).thenReturn(0);
        when(questionRepository.save(any(Question.class))).thenAnswer(inv -> inv.getArgument(0));

        TheoryContentSyncEvent secondaryEvent = new TheoryContentSyncEvent(
                UUID.randomUUID(),
                "QUESTION_PUBLISHED",
                Instant.now(),
                testQId,
                null,
                testQId,
                1,
                "dts-2026-test-30",
                1,
                "SINGLE_CHOICE",
                "Câu hỏi test",
                List.of(
                        new TheoryContentSyncEvent.OptionPayload("A", "Đúng", true, 0),
                        new TheoryContentSyncEvent.OptionPayload("B", "Sai", false, 1)
                ),
                "A",
                false,
                List.of("A", "B"),
                List.of(),
                null,
                null,
                testChId,
                1,
                "Chương 1",
                "PUBLISHED",
                null,
                false
        );
        syncService.handleKafkaEvent(secondaryEvent);
        assertEquals(BANK, CurrentQuestionBank.currentVersion());

        // Now simulate BANK_ACTIVATED then BANK_DELETED
        syncService.handleKafkaEvent(new TheoryContentSyncEvent(
                UUID.randomUUID(), "BANK_ACTIVATED", Instant.now(),
                null, null, null, null, "dts-2026-test-30", null,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, true
        ));
        assertEquals("dts-2026-test-30", CurrentQuestionBank.currentVersion());

        Question unreferenced = Question.builder()
                .id(999).bankVersion("dts-2026-test-30").isActive(true).build();
        when(questionRepository.findByBankVersion("dts-2026-test-30")).thenReturn(List.of(unreferenced));
        lenient().when(jdbcTemplate.queryForObject(contains("EXISTS(SELECT 1 FROM exam_answers"), eq(Boolean.class),
                any(), any(), any(), any(), any(), any(), any())).thenReturn(false);
        lenient().when(jdbcTemplate.queryForObject(contains("EXISTS(SELECT 1 FROM chapter_learning_progress"), eq(Boolean.class),
                any(), any(), any(), any(), any(), any(), any())).thenReturn(false);
        when(jdbcTemplate.query(contains("SELECT bank_version FROM questions"), any(RowMapper.class),
                eq("dts-2026-test-30"), eq(BANK))).thenReturn(List.of(BANK));

        syncService.handleKafkaEvent(new TheoryContentSyncEvent(
                UUID.randomUUID(), "BANK_DELETED", Instant.now(),
                null, null, null, null, "dts-2026-test-30", null,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, false
        ));

        verify(questionRepository).delete(unreferenced);
        verify(jdbcTemplate).update("DELETE FROM question_bank_chapters WHERE bank_version = ?", "dts-2026-test-30");
        assertEquals(BANK, CurrentQuestionBank.currentVersion());
    }
}
