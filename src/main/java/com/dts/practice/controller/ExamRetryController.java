package com.dts.practice.controller;

import com.dts.practice.dto.response.ApiResponse;
import com.dts.practice.security.JwtUserDetails;
import com.dts.practice.service.ExamRetryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/exams")
@RequiredArgsConstructor
@Tag(name = "Exams")
@SecurityRequirement(name = "BearerAuth")
public class ExamRetryController {

    private final ExamRetryService examRetryService;

    @PostMapping("/{examId}/retry")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Retry a completed exam using the active preset or a compliant random exam.")
    @PreAuthorize("hasAuthority('PERM_practice:exam')")
    public ApiResponse<ExamRetryService.RetrySession> retryExam(
            @AuthenticationPrincipal JwtUserDetails user,
            @PathVariable UUID examId,
            @RequestParam(name = "currentPolicy", defaultValue = "false") boolean currentPolicy
    ) {
        return ApiResponse.ok(examRetryService.retryExam(examId, user, currentPolicy));
    }
}