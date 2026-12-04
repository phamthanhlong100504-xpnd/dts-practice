package com.dts.practice.dto.request;

import jakarta.validation.constraints.Size;

public record RecordViolationRequest(
        @Size(max = 64)
        String eventType
) {
}
