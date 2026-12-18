package com.dts.practice.controller;

import com.dts.practice.dto.response.ApiResponse;
import com.dts.practice.dto.response.LearningBankCatalogResponse;
import com.dts.practice.service.LearningBankCatalogService;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import lombok.RequiredArgsConstructor;
import com.dts.practice.security.JwtUserDetails;
import com.dts.practice.service.TheoryProgressEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/questions/learning-catalog")
@SecurityRequirement(name = "BearerAuth")
@RequiredArgsConstructor
public class LearningBankCatalogController {

    private final LearningBankCatalogService service;
    private final ApplicationEventPublisher events;

    @GetMapping
    @PreAuthorize("hasAuthority('PERM_practice:read')")
    public ApiResponse<LearningBankCatalogResponse> get(
            @RequestParam String licenseClass, @AuthenticationPrincipal JwtUserDetails user) {
        var catalog = service.get(licenseClass);
        if (user != null && catalog != null) {
            events.publishEvent(new TheoryProgressEvent.Scope(user.userId(), catalog.licenseClass(), catalog.bankVersion()));
        }
        return ApiResponse.ok(catalog);
    }
}
