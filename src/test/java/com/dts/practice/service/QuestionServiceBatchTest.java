package com.dts.practice.service;

import com.dts.practice.dto.response.QuestionResponse;
import com.dts.practice.entity.Question;
import com.dts.practice.mapper.QuestionMapper;
import com.dts.practice.repository.QuestionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class QuestionServiceBatchTest {

    @Mock
    private QuestionRepository questionRepository;

    @Mock
    private QuestionMapper questionMapper;

    private QuestionService service;

    @BeforeEach
    void setUp() {
        service = new QuestionService(questionRepository, questionMapper);
    }

    @Test
    void getByIdsPreservesOrderFiltersBankAndComputesLicenseCriticalFlag() {
        String currentBank = CurrentQuestionBank.currentVersion();

        Question q1 = Question.builder()
                .id(10)
                .chapter(1)
                .questionText("Câu 10")
                .options("[]")
                .correctAnswer("A")
                .isCritical(true)
                .isActive(true)
                .bankVersion(currentBank)
                .applicableLicenses(List.of("B", "C"))
                .criticalLicenses(List.of("C")) // critical only for C, not B
                .build();

        Question q2 = Question.builder()
                .id(20)
                .chapter(3)
                .questionText("Câu 20")
                .options("[]")
                .correctAnswer("B")
                .isCritical(true)
                .isActive(true)
                .bankVersion(currentBank)
                .applicableLicenses(List.of("B"))
                .criticalLicenses(List.of("B"))
                .build();

        Question inactive = Question.builder()
                .id(30)
                .chapter(1)
                .questionText("Inactive")
                .options("[]")
                .correctAnswer("A")
                .isCritical(false)
                .isActive(false)
                .bankVersion(currentBank)
                .applicableLicenses(List.of("B"))
                .build();

        Question wrongLicense = Question.builder()
                .id(40)
                .chapter(2)
                .questionText("A1 only")
                .options("[]")
                .correctAnswer("C")
                .isCritical(false)
                .isActive(true)
                .bankVersion(currentBank)
                .applicableLicenses(List.of("A1"))
                .build();

        when(questionRepository.findAllById(anyList()))
                .thenReturn(List.of(q1, q2, inactive, wrongLicense));
        when(questionMapper.toResponse(q1)).thenReturn(
                new QuestionResponse(10, 1, "Câu 10", List.of(), true, null, null, "A", "")
        );
        when(questionMapper.toResponse(q2)).thenReturn(
                new QuestionResponse(20, 3, "Câu 20", List.of(), true, null, null, "B", "")
        );

        List<QuestionResponse> result = service.getByIds(List.of(20, 30, 40, 10, 20), "b");

        assertEquals(2, result.size());
        assertEquals(20, result.get(0).id());
        assertTrue(result.get(0).isCritical());
        assertEquals(10, result.get(1).id());
        assertFalse(result.get(1).isCritical());
    }
}
