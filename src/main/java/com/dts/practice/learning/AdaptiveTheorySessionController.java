package com.dts.practice.learning;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/internal/adaptive-theory-sessions")
@ConditionalOnProperty(name={"practice.adaptive-theory.enabled","practice.learning-events.enabled"},havingValue="true")
public class AdaptiveTheorySessionController {
    private final AdaptiveTheorySessionService sessions;

    public AdaptiveTheorySessionController(AdaptiveTheorySessionService sessions) {
        this.sessions=sessions;
    }

    public record Capability(String bankVersion,boolean adaptiveTheory) {}

    @GetMapping("/capability")
    @PreAuthorize("hasAuthority('PERM_learning-executions:start')")
    public ResponseEntity<Capability> capability() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Capability(com.dts.practice.service.CurrentQuestionBank.currentVersion(),true));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('PERM_learning-executions:start')")
    public ResponseEntity<?> start(@RequestBody AdaptiveTheorySessionService.Start request) {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(sessions.start(request));
        } catch (AdaptiveTheorySessionService.Rejected rejected) {
            int status=rejected.getMessage().startsWith("INVALID_") ? 400 : 409;
            return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                    .body(java.util.Map.of("code",rejected.getMessage()));
        }
    }

    @GetMapping("/{executionId}")
    @PreAuthorize("hasAuthority('PERM_learning-executions:start')")
    public ResponseEntity<AdaptiveTheorySessionService.Session> lookup(@PathVariable("executionId") UUID executionId,
                                                                       @RequestParam("owner") UUID owner) {
        var session=sessions.lookup(executionId,owner);
        return session==null ? ResponseEntity.notFound().build()
                : ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(session);
    }
}
