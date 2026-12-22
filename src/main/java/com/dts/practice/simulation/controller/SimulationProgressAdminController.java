package com.dts.practice.simulation.controller;

import com.dts.practice.dto.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import com.dts.practice.simulation.service.SimulationProgressSyncService;

@RestController
@RequestMapping("/api/v1/simulations/admin")
@RequiredArgsConstructor
@SecurityRequirement(name = "BearerAuth")
@Tag(name = "Simulation admin operations")
public class SimulationProgressAdminController {

    private final SimulationProgressSyncService syncService;

    @PostMapping("/progress-backfill")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    @Operation(summary = "Reconcile only MP4 v2 simulation attempts and bookmarks into dts-progress user_simulation_progress")
    public ResponseEntity<ApiResponse<Map<String, Object>>> backfill() {
        return ResponseEntity.ok(ApiResponse.ok(syncService.backfillAll()));
    }
}
