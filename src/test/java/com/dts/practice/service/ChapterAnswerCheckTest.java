package com.dts.practice.service;

import com.dts.practice.controller.QuestionController;
import com.dts.practice.dto.request.RecordChapterAnswerRequest;
import com.dts.practice.entity.Question;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.mapper.QuestionMapper;
import com.dts.practice.repository.QuestionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mapstruct.factory.Mappers;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChapterAnswerCheckTest {
    private final String bank = CurrentQuestionBank.currentVersion();
    private final QuestionRepository repo = mock(QuestionRepository.class);
    private final Question row = Question.builder().id(701).sourceQuestionId(101)
            .bankVersion(bank).chapter(1).applicableLicenses(List.of("B", "A1"))
            .isActive(true).isCritical(true).criticalLicenses(List.of("B"))
            .options("[{\"label\":\"A\"},{\"label\":\"B\"}]").correctAnswer("B")
            .explanation("From Practice").build();
    private QuestionController controller;

    @BeforeEach
    void setup() {
        var mapper = Mappers.getMapper(QuestionMapper.class);
        ReflectionTestUtils.setField(mapper, "objectMapper", new ObjectMapper());
        controller = new QuestionController(new QuestionService(repo, mapper));
        when(repo.findById(701)).thenReturn(Optional.of(row));
    }

    @Test
    void verifiesHttpContractUsedByProgress() throws Exception {
        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(post("/api/v1/questions/chapter/1/check-answer")
                        .param("bankVersion", bank).contentType("application/json")
                        .content("""
                                {"licenseClass":"B","questionId":701,"selectedAnswer":"A"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.questionId").value(701))
                .andExpect(jsonPath("$.data.chapterId").value(1))
                .andExpect(jsonPath("$.data.licenseClass").value("B"))
                .andExpect(jsonPath("$.data.bankVersion").value(bank))
                .andExpect(jsonPath("$.data.correct").value(false))
                .andExpect(jsonPath("$.data.critical").value(true))
                .andExpect(jsonPath("$.data.selectedAnswer").value("A"))
                .andExpect(jsonPath("$.data.correctAnswer").value("B"))
                .andExpect(jsonPath("$.data.explanation").value("From Practice"));
    }

    @Test
    void evaluatesStoredAnswerAndCriticalByLicenseWithoutWriting() {
        var correct = controller.checkChapterAnswer(1, bank, new RecordChapterAnswerRequest("b", 701, " b ")).data();
        assertTrue(correct.correct());
        assertTrue(correct.critical());
        assertEquals("B", correct.selectedAnswer());
        assertEquals("B", correct.correctAnswer());
        assertEquals("From Practice", correct.explanation());
        var wrong = controller.checkChapterAnswer(1, bank, new RecordChapterAnswerRequest("A1", 701, "A")).data();
        assertFalse(wrong.correct());
        assertFalse(wrong.critical());
        verify(repo, times(2)).findById(701);
        verifyNoMoreInteractions(repo);
    }

    @ParameterizedTest
    @ValueSource(strings={"deleted","inactive","otherBank","badKey","badJson","duplicate","unknown","otherChapter","wrongLicense"})
    void rejectsInvalidQuestion(String scenario) {
        switch (scenario) {
            case "deleted" -> row.setDeletedAt(Instant.now());
            case "inactive" -> row.setIsActive(false);
            case "otherBank" -> row.setBankVersion("stale");
            case "badKey" -> row.setCorrectAnswer("C");
            case "badJson" -> row.setOptions("invalid");
            case "duplicate" -> row.setOptions("[{\"label\":\"B\"},{\"label\":\"b\"}]");
            case "unknown" -> when(repo.findById(701)).thenReturn(Optional.empty());
            case "otherChapter" -> row.setChapter(2);
            case "wrongLicense" -> row.setApplicableLicenses(List.of("A1"));
        }
        assertThrows(BusinessException.class, () -> controller.checkChapterAnswer(
                1, bank, new RecordChapterAnswerRequest("B", 701, "A")));
    }

    @ParameterizedTest
    @ValueSource(strings={"C", " ", "AB", "1"})
    void rejectsInvalidOption(String option) {
        assertThrows(BusinessException.class, () -> controller.checkChapterAnswer(
                1, bank, new RecordChapterAnswerRequest("B", 701, option)));
    }

    @Test
    void rejectsStaleCatalogBeforeLookup() {
        var exception = assertThrows(BusinessException.class, () -> controller.checkChapterAnswer(
                1, bank + "-old", new RecordChapterAnswerRequest("B", 701, "A")));
        assertEquals(409, exception.getStatus().value());
        verifyNoInteractions(repo);
    }
}
