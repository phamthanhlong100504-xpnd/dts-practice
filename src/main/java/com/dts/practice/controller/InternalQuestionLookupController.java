package com.dts.practice.controller;

import com.dts.practice.dto.response.ApiResponse;
import com.dts.practice.entity.Question;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.repository.QuestionRepository;
import com.dts.practice.service.CurrentQuestionBank;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

/**
 * Endpoint nội bộ để dts-learning-intelligence tra cứu ngữ cảnh câu hỏi lý thuyết qua HTTP
 * thay vì kết nối JDBC trực tiếp vào cơ sở dữ liệu của dts-practice.
 */
@RestController
@RequestMapping("/api/v1/questions/internal")
@Slf4j
public class InternalQuestionLookupController {

    public static final String INTERNAL_KEY_HEADER = "X-Internal-Key";

    private final QuestionRepository questionRepository;
    private final ObjectMapper objectMapper;
    private final String expectedInternalKey;

    public InternalQuestionLookupController(
            QuestionRepository questionRepository,
            ObjectMapper objectMapper,
            @Value("${exam.progress-outbox.internal-key:${EXAM_PROGRESS_INTERNAL_KEY:dts-internal-secret-progress-2024}}") String expectedInternalKey
    ) {
        this.questionRepository = questionRepository;
        this.objectMapper = objectMapper;
        this.expectedInternalKey = expectedInternalKey;
    }

    @GetMapping("/{questionId:\\d+}")
    public ApiResponse<InternalQuestionDetailPayload> lookupQuestion(
            @PathVariable Integer questionId,
            @RequestHeader(value = INTERNAL_KEY_HEADER, required = false) String providedKey
    ) {
        if (!isAuthorized(providedKey)) {
            throw BusinessException.forbidden("Thiếu hoặc sai khóa xác thực nội bộ X-Internal-Key.");
        }

        String currentBank = CurrentQuestionBank.currentVersion();
        Question question = questionRepository
                .findByBankVersionAndSourceQuestionId(currentBank, questionId)
                .or(() -> questionRepository.findById(questionId).filter(q -> Boolean.TRUE.equals(q.getIsActive())))
                .orElseThrow(() -> BusinessException.notFound("Không tìm thấy câu hỏi #" + questionId));

        List<Map<String, Object>> parsedOptions = List.of();
        if (question.getOptions() != null && !question.getOptions().isBlank()) {
            try {
                parsedOptions = objectMapper.readValue(question.getOptions(), new TypeReference<>() {});
            } catch (Exception ex) {
                log.warn("Không thể parse JSON options cho câu hỏi #{}: {}", questionId, ex.getMessage());
            }
        }

        return ApiResponse.ok(new InternalQuestionDetailPayload(
                question.getId(),
                question.getSourceQuestionId(),
                question.getBankVersion(),
                question.getChapter(),
                question.getQuestionText(),
                parsedOptions,
                question.getCorrectAnswer(),
                Boolean.TRUE.equals(question.getIsCritical()),
                question.getExplanation(),
                question.getImageUrl()
        ));
    }

    private boolean isAuthorized(String providedKey) {
        if (expectedInternalKey == null || expectedInternalKey.isBlank() || providedKey == null || providedKey.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                expectedInternalKey.trim().getBytes(StandardCharsets.UTF_8),
                providedKey.trim().getBytes(StandardCharsets.UTF_8)
        );
    }

    public record InternalQuestionDetailPayload(
            Integer questionId,
            Integer sourceQuestionId,
            String bankVersion,
            Integer chapter,
            String questionText,
            List<Map<String, Object>> options,
            String correctAnswer,
            Boolean isCritical,
            String explanation,
            String imageUrl
    ) {}
}
