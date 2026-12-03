package com.dts.practice.controller;

import com.dts.practice.dto.response.ApiResponse;
import com.dts.practice.service.ContentBuilderQuestionClient;
import com.dts.practice.service.ContentBuilderQuestionSyncService;
import com.dts.practice.service.ContentBuilderQuestionSyncService.ImpactReport;
import com.dts.practice.service.ContentBuilderQuestionSyncService.PresetReplacementResult;
import com.dts.practice.service.ContentBuilderQuestionSyncService.SyncReport;
import com.dts.practice.service.ContentBuilderQuestionSyncService.WarningsReport;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Internal webhook/impact endpoints for dts-content-builder and admin sync/replacement tools.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Question bank sync", description = "Synchronize theory questions from Content Builder")
public class QuestionSyncController {

    private final ContentBuilderQuestionSyncService syncService;
    private final ContentBuilderQuestionClient client;

    @PostMapping("/api/v1/questions/internal/sync")
    public ApiResponse<SyncReport> internalSync(
            @RequestHeader(value = ContentBuilderQuestionClient.INBOUND_SYNC_HEADER, required = false) String token
    ) {
        client.requireSyncAccess(token);
        return ApiResponse.ok(syncService.syncCurrentBank());
    }

    @GetMapping("/api/v1/questions/internal/impact")
    public ApiResponse<ImpactReport> internalImpact(
            @RequestParam UUID cbQuestionId,
            @RequestHeader(value = ContentBuilderQuestionClient.INBOUND_SYNC_HEADER, required = false) String token
    ) {
        client.requireSyncAccess(token);
        return ApiResponse.ok(syncService.checkImpact(cbQuestionId));
    }

    @PostMapping("/api/v1/questions/admin/sync-from-content-builder")
    @SecurityRequirement(name = "BearerAuth")
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('PERM_practice:import')")
    public ApiResponse<SyncReport> manualSync() {
        return ApiResponse.ok(syncService.syncCurrentBank());
    }

    @GetMapping("/api/v1/questions/admin/sync-warnings")
    @SecurityRequirement(name = "BearerAuth")
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('PERM_practice:read')")
    public ApiResponse<WarningsReport> warnings() {
        return ApiResponse.ok(syncService.getWarnings());
    }

    @PostMapping("/api/v1/exams/presets/admin/{presetSetId}/replace-question")
    @SecurityRequirement(name = "BearerAuth")
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('PERM_practice-exam-sets:update')")
    public ApiResponse<PresetReplacementResult> replacePresetQuestion(
            @PathVariable UUID presetSetId,
            @Valid @RequestBody ReplacePresetQuestionRequest request
    ) {
        return ApiResponse.ok(syncService.replacePresetQuestion(
                presetSetId,
                request.oldQuestionId(),
                request.newQuestionId()
        ));
    }

    public record ReplacePresetQuestionRequest(
            @NotNull Integer oldQuestionId,
            @NotNull Integer newQuestionId
    ) {}
}
