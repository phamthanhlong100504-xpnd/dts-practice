package com.dts.practice.simulation.controller;

import com.dts.practice.dto.response.ApiResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import com.dts.practice.simulation.service.SimulationLearningProgressService;

@RestController
@RequestMapping({
        "/api/v1/progress/simulations/learning-overview",
        "/v1/progress/simulations/learning-overview"
})
public class SimulationLearningProgressController {

    private final SimulationLearningProgressService service;

    public SimulationLearningProgressController(SimulationLearningProgressService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('PERM_simulations:read')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> read(
            @RequestParam String licenseClass,
            @RequestParam(required = false) String bankVersion,
            @RequestParam(required = false) Long watermark) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(service.overview(licenseClass, bankVersion)));
    }
}
