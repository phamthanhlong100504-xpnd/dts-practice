package com.dts.practice.service;

import com.dts.practice.dto.response.LearningBankCatalogResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LearningBankCatalogServiceTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Test
    @SuppressWarnings("unchecked")
    void readsChapterTitlesDirectlyFromQuestionsWithoutQuestionBankChaptersJoin() {
        var service = new LearningBankCatalogService(jdbcTemplate);
        var chapter = new LearningBankCatalogResponse.Chapter(1, "Chương 1: Quy định chung", 180, 10);

        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq("B"), anyString(), eq("B")))
                .thenReturn(List.of(chapter));

        LearningBankCatalogResponse result = service.get("b");

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).query(sqlCaptor.capture(), any(RowMapper.class), eq("B"), anyString(), eq("B"));
        String sql = sqlCaptor.getValue();
        assertFalse(sql.contains("question_bank_chapters"));
        assertTrue(sql.contains("q.chapter > 0"));
        assertEquals("B", result.licenseClass());
        assertEquals(180, result.totalQuestions());
        assertEquals(10, result.criticalQuestions());
    }
}
