package com.dts.practice.adminpresets;

import com.dts.practice.adminpresets.AdminPresetModels.Create;
import com.dts.practice.adminpresets.AdminPresetModels.Edit;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.service.CurrentQuestionBank;
import com.dts.practice.service.PresetExamSetValidator;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminPresetDraftAndValidationTest {

    @Test
    void createRejectsDuplicateTitleWithinSameLicense() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AdminPresetService service = new AdminPresetService(jdbc, mock(PresetExamSetValidator.class));
        String bank = CurrentQuestionBank.currentVersion();

        when(jdbc.queryForObject(
                eq("SELECT COUNT(*) FROM preset_exam_sets WHERE code = ? AND license_class = ? AND bank_version = ? AND status IN ('DRAFT', 'PUBLISHED')"),
                eq(Long.class),
                eq("DUP-01"), eq("B"), eq(bank)
        )).thenReturn(0L);
        when(jdbc.queryForObject(
                eq("SELECT COUNT(*) FROM preset_exam_sets WHERE license_class = ? AND bank_version = ? AND status IN ('DRAFT', 'PUBLISHED') AND lower(btrim(title)) = lower(btrim(?))"),
                eq(Long.class),
                eq("B"), eq(bank), eq("Đề thi B1")
        )).thenReturn(1L);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.create(new Create("DUP-01", "Đề thi B1", "B", 1), UUID.randomUUID()));
        assertEquals(409, ex.getStatus().value());
    }

    @Test
    @SuppressWarnings("unchecked")
    void editRejectsDuplicateTitleFromOtherLogicalSet() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AdminPresetService service = new AdminPresetService(jdbc, mock(PresetExamSetValidator.class));
        UUID id = UUID.randomUUID();
        UUID logicalId = UUID.randomUUID();
        AdminPresetModels.Summary draft = new AdminPresetModels.Summary(
                id, logicalId, null, "CODE-1", "Đề gốc", "B", "bank-1",
                1, 30, 20, 1, "DRAFT", 1L, "VALID", Instant.now(), true, false, false
        );

        when(jdbc.query(anyString(), any(RowMapper.class), eq(id))).thenReturn(List.of(draft));
        when(jdbc.queryForObject(
                eq("SELECT COUNT(*) FROM preset_exam_sets WHERE code = ? AND license_class = ? AND bank_version = ? AND status IN ('DRAFT', 'PUBLISHED') AND logical_set_id <> ?"),
                eq(Long.class),
                eq("CODE-1"), eq("B"), eq("bank-1"), eq(logicalId)
        )).thenReturn(0L);
        when(jdbc.queryForObject(
                eq("SELECT COUNT(*) FROM preset_exam_sets WHERE license_class = ? AND bank_version = ? AND status IN ('DRAFT', 'PUBLISHED') AND logical_set_id <> ? AND lower(btrim(title)) = lower(btrim(?))"),
                eq(Long.class),
                eq("B"), eq("bank-1"), eq(logicalId), eq("Đề trùng")
        )).thenReturn(1L);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.edit(id, new Edit(1L, "CODE-1", "Đề trùng", 1, 20), UUID.randomUUID()));
        assertEquals(409, ex.getStatus().value());
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteDraftDeletesQuestionsThenDraftRowAndRejectsPublished() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AdminPresetService service = new AdminPresetService(jdbc, mock(PresetExamSetValidator.class));
        UUID draftId = UUID.randomUUID();
        UUID pubId = UUID.randomUUID();
        AdminPresetModels.Summary draft = new AdminPresetModels.Summary(
                draftId, UUID.randomUUID(), null, "D1", "Nháp 1", "B", "bank-1",
                1, 30, 20, 1, "DRAFT", 1L, "VALID", Instant.now(), true, false, false
        );
        AdminPresetModels.Summary pub = new AdminPresetModels.Summary(
                pubId, UUID.randomUUID(), null, "P1", "Công bố 1", "B", "bank-1",
                1, 30, 20, 1, "PUBLISHED", 1L, "PUBLISHED", Instant.now(), false, false, true
        );

        when(jdbc.query(anyString(), any(RowMapper.class), eq(pubId))).thenReturn(List.of(pub));
        BusinessException ex = assertThrows(BusinessException.class, () -> service.deleteDraft(pubId));
        assertEquals(409, ex.getStatus().value());
        verify(jdbc, never()).update(eq("DELETE FROM preset_exam_sets WHERE id = ? AND status = 'DRAFT'"), eq(pubId));

        when(jdbc.query(anyString(), any(RowMapper.class), eq(draftId))).thenReturn(List.of(draft));
        when(jdbc.queryForObject(eq("SELECT COUNT(*) FROM exams WHERE preset_exam_set_id = ?"), eq(Long.class), eq(draftId)))
                .thenReturn(0L);
        service.deleteDraft(draftId);
        verify(jdbc).update("DELETE FROM preset_exam_set_questions WHERE preset_exam_set_id = ?", draftId);
        verify(jdbc).update("DELETE FROM preset_exam_sets WHERE id = ? AND status = 'DRAFT'", draftId);
    }
}
