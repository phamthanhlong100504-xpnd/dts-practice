package com.dts.practice.controller;

import com.dts.practice.dto.request.PauseExamRequest;
import com.dts.practice.dto.request.RecordViolationRequest;
import com.dts.practice.dto.request.StartExamRequest;
import com.dts.practice.dto.request.SubmitAnswerRequest;
import com.dts.practice.dto.response.*;
import com.dts.practice.security.JwtUserDetails;
import com.dts.practice.service.ActiveExamService;
import com.dts.practice.service.ExamService;
import com.dts.practice.service.ExamSessionFeedbackService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/exams")
@RequiredArgsConstructor
@Tag(name = "Exams", description = "Start, take, and review driving license practice exams")
@SecurityRequirement(name = "BearerAuth")
public class ExamController {

    private final ExamService examService;
    private final ActiveExamService activeExamService;
    private final ExamSessionFeedbackService examSessionFeedbackService;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Start a new exam or practice session")
    @PreAuthorize("hasAuthority('PERM_practice:exam')")
    public ApiResponse<ExamSessionResponse> startExam(
            @AuthenticationPrincipal JwtUserDetails user,
            @Valid @RequestBody StartExamRequest request) {
        return ApiResponse.ok(examService.startExam(user, request));
    }

    @GetMapping("/active")
    @Operation(summary = "Get the latest active session for the current user and license class")
    @PreAuthorize("hasAuthority('PERM_practice:read')")
    public ApiResponse<ActiveExamResponse> getActiveExam(
            @AuthenticationPrincipal JwtUserDetails user,
            @RequestParam String examType) {
        return ApiResponse.ok(
                activeExamService.getActiveExam(user.userId(), examType)
        );
    }

    @GetMapping("/{examId}")
    @Operation(summary = "Get exam session details")
    @PreAuthorize("hasAuthority('PERM_practice:read')")
    public ApiResponse<ExamSessionResponse> getSession(
            @AuthenticationPrincipal JwtUserDetails user,
            @PathVariable UUID examId) {
        return ApiResponse.ok(
                examSessionFeedbackService.getSession(
                        examId,
                        user.userId()
                )
        );
    }

    @PostMapping("/{examId}/pause")
    @Operation(summary = "Pause the timer and save the current question")
    @PreAuthorize("hasAuthority('PERM_practice:exam')")
    public ApiResponse<ExamSessionResponse> pauseExam(
            @AuthenticationPrincipal JwtUserDetails user,
            @PathVariable UUID examId,
            @Valid @RequestBody PauseExamRequest request) {
        return ApiResponse.ok(
                examSessionFeedbackService.pauseExam(
                        examId,
                        user.userId(),
                        request.currentQuestionId()
                )
        );
    }

    @PostMapping("/{examId}/resume")
    @Operation(summary = "Resume a paused exam with its remaining time")
    @PreAuthorize("hasAuthority('PERM_practice:exam')")
    public ApiResponse<ExamSessionResponse> resumeExam(
            @AuthenticationPrincipal JwtUserDetails user,
            @PathVariable UUID examId) {
        return ApiResponse.ok(
                examSessionFeedbackService.resumeExam(
                        examId,
                        user.userId()
                )
        );
    }

    @PostMapping("/{examId}/answers")
    @Operation(summary = "Submit an answer for a question (in practice mode, returns explanation)")
    @PreAuthorize("hasAuthority('PERM_practice:exam')")
    public ApiResponse<SubmitAnswerResponse> submitAnswer(
            @AuthenticationPrincipal JwtUserDetails user,
            @PathVariable UUID examId,
            @Valid @RequestBody SubmitAnswerRequest request) {
        return ApiResponse.ok(
                examService.submitAnswer(
                        examId,
                        user.userId(),
                        request
                )
        );
    }

    @PostMapping("/{examId}/finish")
    @Operation(summary = "Finish exam and get results")
    @PreAuthorize("hasAuthority('PERM_practice:exam')")
    public ApiResponse<ExamResultResponse> finishExam(
            @AuthenticationPrincipal JwtUserDetails user,
            @PathVariable UUID examId) {
        return ApiResponse.ok(
                examService.finishExam(examId, user.userId())
        );
    }

    @PostMapping("/{examId}/violations")
    @Operation(summary = "Record a strict exam violation (e.g. tab switch) and auto-submit on limit")
    @PreAuthorize("hasAuthority('PERM_practice:exam')")
    public ApiResponse<ExamViolationResponse> recordViolation(
            @AuthenticationPrincipal JwtUserDetails user,
            @PathVariable UUID examId,
            @Valid @RequestBody(required = false) RecordViolationRequest request) {
        return ApiResponse.ok(
                examService.recordViolation(
                        examId,
                        user.userId(),
                        request != null ? request.eventType() : null
                )
        );
    }

    @GetMapping("/{examId}/result")
    @Operation(summary = "Get exam result (must be completed)")
    @PreAuthorize("hasAuthority('PERM_practice:read')")
    public ApiResponse<ExamResultResponse> getResult(
            @AuthenticationPrincipal JwtUserDetails user,
            @PathVariable UUID examId) {
        return ApiResponse.ok(
                examService.getExamResult(examId, user.userId())
        );
    }

    @GetMapping("/history")
    @Operation(summary = "Get exam history for current user")
    @PreAuthorize("hasAuthority('PERM_practice:read')")
    public ApiResponse<Page<ExamHistoryResponse>> getHistory(
            @AuthenticationPrincipal JwtUserDetails user,
            Pageable pageable) {
        return ApiResponse.ok(
                examService.getExamHistory(user.userId(), pageable)
        );
    }

    @GetMapping("/leaderboard")
    @Operation(summary = "Get top scores leaderboard")
    @PreAuthorize("hasAuthority('PERM_practice:read')")
    public ApiResponse<List<ExamService.LeaderboardEntry>> getLeaderboard(
            @RequestParam(required = false) String examType,
            @RequestParam(required = false, defaultValue = "all") String period) {
        return ApiResponse.ok(
                examService.getLeaderboard(examType, period)
        );
    }
}