package com.dts.practice.learning;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/internal/learning-catalog/theory")
@ConditionalOnProperty(name="practice.learning-results.catalog-proof-enabled",havingValue="true")
public class PracticeTheoryCatalogController {
    private final PracticeTheoryCatalog catalog;

    public PracticeTheoryCatalogController(PracticeTheoryCatalog catalog) {
        this.catalog=catalog;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('PERM_learning-results:reconcile')")
    public ResponseEntity<PracticeTheoryCatalog.Proof> proof(@RequestParam("licenseClass") String license) {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(catalog.current(license));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
        }
    }
}
