package com.dts.practice.dto.response;

import java.util.UUID;

public record ExamViolationResponse(
        UUID examId,
        String status,
        int tabSwitchCount,
        int maxTabSwitchCount,
        boolean autoSubmitted,
        String violationReason
) {
}
