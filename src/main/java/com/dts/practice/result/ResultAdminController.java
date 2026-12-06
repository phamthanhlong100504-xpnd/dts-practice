package com.dts.practice.result;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/v1/results/admin")
public class ResultAdminController {

    private final ResultAdminService service;

    public ResultAdminController(ResultAdminService service) {
        this.service = service;
    }

    @PreAuthorize("hasAuthority('ROLE_ADMIN') and hasAuthority('PERM_reports:read')")
    @GetMapping("/analytics/overview")
    public ResponseEntity<Map<String, Object>> overview(
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(required = false) String licenseClass,
            @RequestParam(required = false) String module,
            @RequestParam(required = false) String examMode) {
        Instant now = Instant.now();
        return safe(service.overview(service.parseScope(from, to, licenseClass, module, examMode, now), now));
    }

    @PreAuthorize("hasAuthority('ROLE_ADMIN') and hasAuthority('PERM_reports:read')")
    @GetMapping("/analytics/trends")
    public ResponseEntity<Map<String, Object>> trends(
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(required = false) String licenseClass,
            @RequestParam(required = false) String module,
            @RequestParam(required = false) String examMode) {
        Instant now = Instant.now();
        return safe(service.trends(service.parseScope(from, to, licenseClass, module, examMode, now), now));
    }

    @PreAuthorize("hasAuthority('ROLE_ADMIN') and hasAuthority('PERM_reports:read')")
    @GetMapping("/analytics/breakdown")
    public ResponseEntity<Map<String, Object>> breakdown(
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(required = false) String licenseClass,
            @RequestParam(required = false) String module,
            @RequestParam(required = false) String examMode) {
        Instant now = Instant.now();
        return safe(service.breakdown(service.parseScope(from, to, licenseClass, module, examMode, now), now));
    }

    @PreAuthorize("hasAuthority('ROLE_ADMIN') and hasAuthority('PERM_reports:read')")
    @GetMapping(value = "/analytics/export", produces = "text/csv;charset=UTF-8")
    public ResponseEntity<byte[]> export(
            @RequestParam(defaultValue = "results") String type,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(required = false) String licenseClass,
            @RequestParam(required = false) String module,
            @RequestParam(required = false) String examMode) {
        if (!"results".equals(type)) {
            throw ResultScopeHelper.invalid("Unsupported export type: " + type);
        }
        Instant now = Instant.now();
        var scope = service.parseScope(from, to, licenseClass, module, examMode, now);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"dts-admin-results.csv\"")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(service.exportCsv(scope, now));
    }

    @PreAuthorize("hasAuthority('ROLE_ADMIN') and hasAuthority('PERM_system-status:read')")
    @GetMapping("/operations/status")
    public ResponseEntity<Map<String, Object>> operationsStatus() {
        var out = new LinkedHashMap<String, Object>();
        out.put("sourceService", "dts-practice");
        out.put("asOf", Instant.now());
        out.put("dataStatus", "READY");
        out.put("missingSources", List.of());
        out.put("warnings", List.of());
        return safe(out);
    }

    private static <T> ResponseEntity<T> safe(T data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data);
    }
}
