package com.dts.practice.service;

import com.dts.practice.entity.PresetExamSet;
import com.dts.practice.entity.PresetExamSetQuestion;
import com.dts.practice.entity.Question;
import com.dts.practice.enums.PresetExamSetStatus;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.repository.PresetExamSetQuestionRepository;
import com.dts.practice.repository.QuestionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class PresetExamSetValidator {

    private static final String CURRENT_BANK = CurrentQuestionBank.currentVersion();

    private final PresetExamSetQuestionRepository presetQuestionRepository;
    private final QuestionRepository questionRepository;

    @Transactional(readOnly = true)
    public ValidatedPreset validate(PresetExamSet set) {
        if (set.getStatus() != PresetExamSetStatus.PUBLISHED) {
            throw BusinessException.notFound("Preset exam set not found");
        }
        return validateContent(set, presetQuestionRepository
                .findByPresetExamSetIdOrderByQuestionOrderAsc(set.getId()));
    }

    /** Reuses precisely the learner preset matrix/eligibility validator for isolated drafts. */
    @Transactional(readOnly = true)
    public ValidatedPreset validateDraft(PresetExamSet set, List<PresetExamSetQuestion> entries) {
        if (set.getStatus() != PresetExamSetStatus.DRAFT) {
            throw BusinessException.conflict("Only a draft can be validated");
        }
        return validateContent(set, entries);
    }

    private ValidatedPreset validateContent(PresetExamSet set, List<PresetExamSetQuestion> entries) {
        if (!CURRENT_BANK.equals(set.getBankVersion())) {
            throw invalid(set, "không thuộc bộ câu hỏi hiện hành");
        }

        if (entries == null || entries.isEmpty() || entries.size() > 200) {
            throw invalid(set, "số câu hỏi phải nằm trong khoảng 1 đến 200");
        }

        if (!Objects.equals(set.getTotalQuestions(), entries.size())) {
            throw invalid(set, "tổng số câu chưa khớp với danh sách câu hỏi");
        }

        if (set.getDurationMinutes() == null || set.getDurationMinutes() < 1 || set.getDurationMinutes() > 300) {
            throw invalid(set, "thời gian làm bài không hợp lệ");
        }

        List<Integer> questionIds = new ArrayList<>();
        Set<Integer> uniqueIds = new HashSet<>();

        for (int index = 0; index < entries.size(); index++) {
            PresetExamSetQuestion entry = entries.get(index);

            if (!Objects.equals(
                    entry.getQuestionOrder(),
                    index + 1
            )) {
                throw invalid(set, "thứ tự câu hỏi không liên tục");
            }

            if (!uniqueIds.add(entry.getQuestionId())) {
                throw invalid(set, "có câu hỏi trùng lặp");
            }

            questionIds.add(entry.getQuestionId());
        }

        Map<Integer, Question> questionsById = questionRepository
                .findAllById(questionIds)
                .stream()
                .collect(Collectors.toMap(
                        Question::getId,
                        question -> question
                ));

        List<Question> orderedQuestions = new ArrayList<>();
        Integer criticalQuestionId = null;

        for (Integer questionId : questionIds) {
            Question question = questionsById.get(questionId);

            if (question == null || !Boolean.TRUE.equals(question.getIsActive())) {
                throw BusinessException.conflict(
                        "Bộ đề " + set.getCode() + " đang được cập nhật nội dung câu hỏi, vui lòng chọn bộ đề khác hoặc thử lại sau"
                );
            }

            if (!CURRENT_BANK.equals(question.getBankVersion())
                    || question.getApplicableLicenses() == null
                    || !question.getApplicableLicenses().contains(set.getLicenseClass())) {
                throw invalid(
                        set,
                        "câu hỏi không thuộc phiên bản hoặc hạng bằng"
                );
            }

            boolean criticalForLicense =
                    question.getCriticalLicenses() != null
                            && question.getCriticalLicenses()
                                    .contains(set.getLicenseClass());

            if (criticalForLicense
                    && !Boolean.TRUE.equals(
                            question.getIsCritical()
                    )) {
                throw invalid(
                        set,
                        "nhãn câu điểm liệt không hợp lệ"
                );
            }

            if (criticalForLicense && criticalQuestionId == null) {
                criticalQuestionId = questionId;
            }

            orderedQuestions.add(question);
        }

        return new ValidatedPreset(
                List.copyOf(orderedQuestions),
                criticalQuestionId
        );
    }

    private BusinessException invalid(
            PresetExamSet set,
            String reason
    ) {
        return BusinessException.conflict(
                "Bộ đề " + set.getCode() + ": " + reason
        );
    }

    public record ValidatedPreset(
            List<Question> questions,
            Integer criticalQuestionId
    ) {}
}