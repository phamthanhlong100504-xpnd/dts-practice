package com.dts.practice.result;

import com.dts.practice.security.JwtUserDetails;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/v1/results/me")
public class ResultMeController {

    private final ResultReadService service;

    public ResultMeController(ResultReadService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    public ResponseEntity<Map<String, Object>> overview(@AuthenticationPrincipal JwtUserDetails user) {
        return ok(service.getOverview(ResultScopeHelper.requireUserId(user)));
    }

    @GetMapping("/statistics")
    public ResponseEntity<Map<String, Object>> statistics(
            @AuthenticationPrincipal JwtUserDetails user,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "DAY") String interval) {
        return ok(service.getStatistics(ResultScopeHelper.requireUserId(user), from, to, interval));
    }

    @GetMapping("/summaries")
    public ResponseEntity<Map<String, Object>> summaries(
            @AuthenticationPrincipal JwtUserDetails user,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ok(service.getSummaries(ResultScopeHelper.requireUserId(user), Math.max(0, page), Math.clamp(size, 1, 100)));
    }

    @GetMapping("/summaries/status")
    public ResponseEntity<Map<String, Object>> summaryStatus(@AuthenticationPrincipal JwtUserDetails user) {
        return ok(service.getSummaryStatus(ResultScopeHelper.requireUserId(user)));
    }

    @GetMapping("/summaries/progress")
    public ResponseEntity<Map<String, Object>> summaryProgress(
            @AuthenticationPrincipal JwtUserDetails user,
            @RequestParam(defaultValue = "EXAM") String targetType) {
        return ok(service.getSummaryProgress(ResultScopeHelper.requireUserId(user), targetType));
    }

    @GetMapping("/summaries/resume")
    public ResponseEntity<Map<String, Object>> summaryResume(@AuthenticationPrincipal JwtUserDetails user) {
        ResultScopeHelper.requireUserId(user);
        return ResponseEntity.ok().build();
    }

    @GetMapping("/history")
    public ResponseEntity<Map<String, Object>> history(
            @AuthenticationPrincipal JwtUserDetails user,
            @RequestParam(required = false) String targetType,
            @RequestParam(required = false) UUID targetId,
            @RequestParam(required = false) String result,
            @RequestParam(required = false) String activityType,
            @RequestParam(required = false) String licenseClass,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @PageableDefault(sort = "completedAt", direction = Sort.Direction.DESC, size = 20) Pageable pageable) {
        int size = Math.clamp(pageable.getPageSize(), 1, 100);
        String dir = pageable.getSort().stream()
                .findFirst()
                .map(o -> o.getDirection().name())
                .orElse("DESC");
        return ok(service.getHistory(
                ResultScopeHelper.requireUserId(user),
                targetType, targetId, result, activityType, licenseClass, from, to,
                Math.max(0, pageable.getPageNumber()), size, dir));
    }

    @GetMapping("/history/{resultId}")
    public ResponseEntity<Map<String, Object>> historyDetail(
            @AuthenticationPrincipal JwtUserDetails user,
            @PathVariable UUID resultId) {
        return ok(service.getHistoryDetail(ResultScopeHelper.requireUserId(user), resultId));
    }

    @GetMapping("/recent")
    public ResponseEntity<List<Map<String, Object>>> recent(
            @AuthenticationPrincipal JwtUserDetails user,
            @RequestParam(defaultValue = "10") int limit) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.getRecentActivities(ResultScopeHelper.requireUserId(user), limit));
    }

    @GetMapping("/analytics")
    public ResponseEntity<Map<String, Object>> theoryAnalytics(
            @AuthenticationPrincipal JwtUserDetails user,
            @RequestParam(required = false) String licenseClass,
            @RequestParam(defaultValue = "30D") String period) {
        return ok(service.getTheoryAnalytics(ResultScopeHelper.requireUserId(user), licenseClass, period));
    }

    @GetMapping("/analytics/combined")
    public ResponseEntity<Map<String, Object>> combinedAnalytics(
            @AuthenticationPrincipal JwtUserDetails user,
            @RequestParam String licenseClass,
            @RequestParam(defaultValue = "30D") String period,
            @RequestParam(required = false) Long watermark,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant asOf) {
        return ok(service.getCombinedAnalytics(ResultScopeHelper.requireUserId(user), licenseClass, period, asOf));
    }

    @GetMapping("/history/simulations")
    public ResponseEntity<Map<String, Object>> simulationHistory(
            @AuthenticationPrincipal JwtUserDetails user,
            @RequestParam String licenseClass,
            @RequestParam(required = false) String activityType,
            @RequestParam(required = false) String result,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "0") String page,
            @RequestParam(defaultValue = "20") String size,
            @RequestParam(defaultValue = "completedAt,desc") String sort,
            @RequestParam(required = false) Long watermark,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant asOf) {
        int pageNum = ResultScopeHelper.parseInt(page, 0, Integer.MAX_VALUE, "page");
        int sizeNum = ResultScopeHelper.parseInt(size, 1, 100, "size");
        return ok(service.getSimulationHistory(
                ResultScopeHelper.requireUserId(user),
                licenseClass, activityType, result, from, to, pageNum, sizeNum, sort, asOf));
    }

    private static ResponseEntity<Map<String, Object>> ok(Map<String, Object> body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
