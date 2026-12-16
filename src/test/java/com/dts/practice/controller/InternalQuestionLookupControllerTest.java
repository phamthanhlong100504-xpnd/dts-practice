package com.dts.practice.controller;

import com.dts.practice.entity.Question;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.repository.QuestionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InternalQuestionLookupControllerTest {

    @Mock
    private QuestionRepository questionRepository;

    @Test
    @DisplayName("Từ chối 403 nếu thiếu hoặc sai X-Internal-Key, trả về câu hỏi khi hợp lệ")
    void enforcesInternalKeyAndReturnsQuestionPayload() {
        InternalQuestionLookupController controller = new InternalQuestionLookupController(
                questionRepository, new ObjectMapper(), "internal-secret");

        assertThrows(BusinessException.class, () -> controller.lookupQuestion(867, null));
        assertThrows(BusinessException.class, () -> controller.lookupQuestion(867, "wrong"));

        Question question = Question.builder()
                .id(867)
                .sourceQuestionId(267)
                .bankVersion("dts-2026-600-v1")
                .chapter(4)
                .questionText("Xe ô tô phải có đủ các loại đèn nào?")
                .options("[{\"label\":\"A\",\"text\":\"Đèn pha\"}]")
                .correctAnswer("A")
                .isCritical(false)
                .imageUrl("https://cdn.dts.test/q867.webp")
                .isActive(true)
                .build();

        when(questionRepository.findByBankVersionAndSourceQuestionId("dts-2026-600-v1", 867))
                .thenReturn(Optional.empty());
        when(questionRepository.findById(867)).thenReturn(Optional.of(question));

        var response = controller.lookupQuestion(867, "internal-secret");
        assertTrue(response.success());
        assertEquals(867, response.data().questionId());
        assertEquals("dts-2026-600-v1", response.data().bankVersion());
        assertEquals("https://cdn.dts.test/q867.webp", response.data().imageUrl());
        assertEquals(1, response.data().options().size());
    }
}
