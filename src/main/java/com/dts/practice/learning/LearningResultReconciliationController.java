package com.dts.practice.learning;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

@RestController
@RequestMapping("/api/v1/internal/learning-results")
@ConditionalOnProperty(name = "practice.learning-results.reconciliation-enabled", havingValue = "true")
public class LearningResultReconciliationController {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public LearningResultReconciliationController(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('PERM_learning-results:reconcile')")
    public ResponseEntity<JsonNode> finalized(@RequestParam String resultKey) throws IOException {
        if (resultKey.isBlank() || resultKey.length() > 255) return ResponseEntity.badRequest().build();
        var results = jdbc.query("""
                SELECT payload::text FROM learning_event_outbox WHERE result_key=?
                """, (row,n) -> row.getString(1), resultKey);
        if (results.isEmpty()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(json.readTree(results.get(0)));
    }
}
