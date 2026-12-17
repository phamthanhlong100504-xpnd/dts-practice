package com.dts.practice.adminpresets;

import com.dts.practice.adminpresets.AdminPresetModels.PickRandomRequest;
import com.dts.practice.adminpresets.AdminPresetModels.ChapterPickItem;
import com.dts.practice.adminpresets.AdminPresetModels.Summary;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.service.CurrentQuestionBank;
import com.dts.practice.service.PresetExamSetValidator;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AdminPresetStandardMatrixTest {
    private final String bank = CurrentQuestionBank.DEFAULT_VERSION;
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final AdminPresetService service = new AdminPresetService(jdbc, mock(PresetExamSetValidator.class));
    private final UUID draftId = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();

    @Test
    void policyReturnsPooledChaptersAndKeepsQuotaCompatibility() {
        var matrix = service.matrix("B1");
        assertEquals("CSGT_2262_2025_600_V1", matrix.matrixPolicyVersion());
        assertEquals(bank, matrix.bankVersion());
        assertEquals(25, matrix.totalQuestions());
        assertEquals(1, matrix.criticalQuestionCount());
        assertEquals(Map.of(1, 8, 2, 1, 3, 1, 5, 8, 6, 6), matrix.chapterQuotas());
        assertEquals(List.of(3, 4), matrix.chapterGroups().get(3));
        assertFalse(matrix.chapterQuotas().containsKey(4));
        assertEquals(List.of(3), service.matrix("B").chapterGroups().get(3));
        assertEquals(List.of(4), service.matrix("B").chapterGroups().get(4));
        assertFalse(matrix.editable());
        verifyNoInteractions(jdbc);
    }

    @SuppressWarnings("unchecked")
    private void prepareDraft(String status) {
        var draft = new Summary(draftId, draftId, null, "T01", "Test", "B1", bank,
                1, 25, 19, 1, status, 1L, "VALID", Instant.now(), false);
        when(jdbc.query(contains("FROM preset_exam_sets p WHERE p.id = ?"),
                any(RowMapper.class), eq(draftId))).thenReturn(List.of(draft));
    }

    @Test
    void standardRejectsAppendManualQuotaAndCustomDurationBeforeSelection() {
        prepareDraft("DRAFT");
        for (var request : List.of(
                new PickRandomRequest(List.of(), false, null, true),
                new PickRandomRequest(List.of(new ChapterPickItem(null, 3, 1, false)), true, null, true),
                new PickRandomRequest(List.of(), true, 20, true))) {
            assertThrows(BusinessException.class, () -> service.pickRandom(draftId, request, actor));
        }
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void standardRejectsPublishedPreset() {
        prepareDraft("PUBLISHED");
        assertThrows(BusinessException.class, () -> service.pickRandom(
                draftId, new PickRandomRequest(List.of(), true, null, true), actor));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void missingCriticalNeverDeletesDraftQuestions() {
        prepareDraft("DRAFT");
        when(jdbc.queryForList(contains("LIMIT 1 FOR SHARE"), eq(Integer.class),
                eq(bank), eq("B1"), eq("B1"))).thenReturn(List.of());
        var ex = assertThrows(BusinessException.class, () -> service.pickRandom(
                draftId, new PickRandomRequest(List.of(), true, null, true), actor));
        assertTrue(ex.getMessage().contains("điểm liệt"));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }
}
