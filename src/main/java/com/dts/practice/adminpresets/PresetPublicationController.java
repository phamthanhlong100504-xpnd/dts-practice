package com.dts.practice.adminpresets;

import com.dts.practice.dto.response.ApiResponse;
import com.dts.practice.security.JwtUserDetails;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/** Publication, archival, version history, and affected-question resolution on preset_exam_sets. */
@RestController
@RequestMapping("/api/v1/exams/admin/presets")
public class PresetPublicationController {
    private final PresetPublicationService service;
    private final PresetBatchUpdateQueue batchQueue;

    public PresetPublicationController(PresetPublicationService service, PresetBatchUpdateQueue batchQueue) {
        this.service = service;
        this.batchQueue = batchQueue;
    }

    @PostMapping("/{id}/publish")
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('PERM_practice-exam-sets:publish')")
    public ResponseEntity<ApiResponse<PresetPublicationService.Receipt>> publish(
            @PathVariable UUID id,
            @AuthenticationPrincipal JwtUserDetails actor
    ) {
        return noStore(service.publish(id, actor.userId()));
    }

    @PostMapping("/{id}/archive")
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('PERM_practice-exam-sets:archive')")
    public ResponseEntity<ApiResponse<PresetPublicationService.Receipt>> archive(
            @PathVariable UUID id,
            @AuthenticationPrincipal JwtUserDetails actor
    ) {
        return noStore(service.archive(id, actor.userId()));
    }

    @GetMapping("/{id}/review")
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('PERM_practice-exam-sets:read')")
    public ResponseEntity<ApiResponse<PresetPublicationService.Review>> review(@PathVariable UUID id) {
        return noStore(service.review(id));
    }

    @GetMapping("/logical/{logicalId}/versions")
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('PERM_practice-exam-sets:read')")
    public ResponseEntity<ApiResponse<List<PresetPublicationService.Version>>> versions(@PathVariable UUID logicalId) {
        return noStore(service.versions(logicalId));
    }

    @GetMapping("/affected")
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('PERM_practice-exam-sets:read')")
    public ResponseEntity<ApiResponse<List<PresetPublicationService.AffectedPresetSummary>>> affected() {
        return noStore(service.listAffectedPresets());
    }

    @GetMapping("/affected/batch")
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('PERM_practice-exam-sets:read')")
    public ResponseEntity<ApiResponse<PresetBatchUpdateQueue.Snapshot>> affectedBatch() {
        return noStore(batchQueue.current());
    }

    @PostMapping("/affected/batch")
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('PERM_practice-exam-sets:publish')")
    public ResponseEntity<ApiResponse<PresetBatchUpdateQueue.Snapshot>> startAffectedBatch(
            @AuthenticationPrincipal JwtUserDetails actor
    ) {
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(batchQueue.start(actor.userId())));
    }

    @PostMapping("/{id}/resolve-version")
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('PERM_practice-exam-sets:publish')")
    public ResponseEntity<ApiResponse<PresetPublicationService.Receipt>> resolveVersion(
            @PathVariable UUID id,
            @RequestBody PresetPublicationService.ResolvePresetRequest request,
            @AuthenticationPrincipal JwtUserDetails actor
    ) {
        return noStore(service.resolveAffectedPreset(id, request, actor.userId()));
    }

    private static <T> ResponseEntity<ApiResponse<T>> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(body));
    }
}
