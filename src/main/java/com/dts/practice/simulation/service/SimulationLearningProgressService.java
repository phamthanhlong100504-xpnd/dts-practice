package com.dts.practice.simulation.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import com.dts.practice.simulation.exception.SimulationFailure;
import com.dts.practice.simulation.model.SimulationBank;
import com.dts.practice.simulation.security.SimulationAccess;

@Service
@Transactional(readOnly = true)
public class SimulationLearningProgressService {

    private final JdbcTemplate jdbc;
    private final SimulationBankClient banks;
    private final SimulationAccess access;

    public SimulationLearningProgressService(
            JdbcTemplate jdbc,
            SimulationBankClient banks,
            SimulationAccess access) {
        this.jdbc = jdbc;
        this.banks = banks;
        this.access = access;
    }

    public Map<String, Object> overview(String licenseClass, String bankVersion) {
        var actor = access.read(false);
        UUID userId = actor.userId();
        String license = SimulationLicensePolicy.require(licenseClass);

        if (bankVersion != null && !bankVersion.isBlank() && !bankVersion.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")) {
            throw SimulationFailure.invalid("Invalid bankVersion");
        }

        SimulationBank.Snapshot bank = (bankVersion == null || bankVersion.isBlank())
                ? banks.current()
                : banks.load(bankVersion);
        String resolvedBank = bank.bankVersion();
        Instant now = Instant.now();

        Map<UUID, BestAttempt> bestByScenario = new HashMap<>();
        jdbc.query("""
                SELECT scenario_id,
                       MAX(score) AS best_score,
                       MAX(completed_at) AS last_studied_at
                FROM simulation_attempts
                WHERE user_id = ?
                  AND bank_version = ?
                  AND status = 'COMPLETED'
                GROUP BY scenario_id
                """,
                rs -> {
                    Timestamp ts = rs.getTimestamp("last_studied_at");
                    bestByScenario.put(
                            rs.getObject("scenario_id", UUID.class),
                            new BestAttempt(
                                    rs.getObject("best_score") != null ? rs.getInt("best_score") : null,
                                    ts != null ? ts.toInstant() : null
                            )
                    );
                },
                userId, resolvedBank);

        Set<UUID> bookmarked = new HashSet<>(jdbc.queryForList("""
                SELECT scenario_id
                FROM simulation_bookmarks
                WHERE user_id = ?
                  AND bank_version = ?
                """,
                UUID.class, userId, resolvedBank));

        Map<Integer, List<SimulationBank.Scenario>> byChapter = new HashMap<>();
        for (SimulationBank.Scenario scenario : bank.scenarios()) {
            byChapter.computeIfAbsent(scenario.chapterId(), k -> new ArrayList<>()).add(scenario);
        }

        List<Map<String, Object>> chapterRows = new ArrayList<>();
        int totalAll = 0;
        int practicedAll = 0;
        int perfectAll = 0;
        int needReviewAll = 0;
        int bookmarkAll = 0;

        List<SimulationBank.Chapter> sortedChapters = bank.chapters().stream()
                .sorted(Comparator.comparingInt(SimulationBank.Chapter::chapterId))
                .toList();

        for (SimulationBank.Chapter chapter : sortedChapters) {
            List<SimulationBank.Scenario> scenarios = byChapter.getOrDefault(chapter.chapterId(), List.of());
            int total = chapter.totalScenarios() > 0 ? chapter.totalScenarios() : scenarios.size();
            int practiced = 0;
            int perfect = 0;
            int needReview = 0;
            int bookmarks = 0;
            Instant lastStudied = null;

            for (SimulationBank.Scenario s : scenarios) {
                BestAttempt attempt = bestByScenario.get(s.scenarioId());
                if (attempt != null && attempt.bestScore() != null) {
                    practiced++;
                    if (attempt.bestScore() == 5) {
                        perfect++;
                    } else {
                        needReview++;
                    }
                    if (attempt.lastStudiedAt() != null && (lastStudied == null || attempt.lastStudiedAt().isAfter(lastStudied))) {
                        lastStudied = attempt.lastStudiedAt();
                    }
                }
                if (bookmarked.contains(s.scenarioId())) {
                    bookmarks++;
                }
            }

            totalAll += total;
            practicedAll += practiced;
            perfectAll += perfect;
            needReviewAll += needReview;
            bookmarkAll += bookmarks;

            var row = new LinkedHashMap<String, Object>();
            row.put("chapterId", chapter.chapterId());
            row.put("chapterName", bank.chapterName(chapter));
            row.put("totalScenarios", total);
            row.put("practicedScenarios", practiced);
            row.put("completionPercent", percent(practiced, total));
            row.put("needReviewCount", needReview);
            row.put("perfectScenarios", perfect);
            row.put("bookmarkedScenarios", bookmarks);
            row.put("bookmarkCount", bookmarks);
            row.put("lastStudiedAt", lastStudied);
            row.put("status", status(practiced, total));
            row.put("navigation", Map.of(
                    "targetKind", "SIMULATION_CHAPTER",
                    "chapterId", chapter.chapterId(),
                    "bankVersion", resolvedBank,
                    "path", "/practice/simulations/chapters/" + chapter.chapterId()
            ));
            chapterRows.add(row);
        }

        var sync = new LinkedHashMap<String, Object>();
        sync.put("sequence", 1L);
        sync.put("asOf", now);
        sync.put("receivedAt", now);
        sync.put("complete", true);
        sync.put("bankReady", true);
        sync.put("bankVersion", resolvedBank);
        sync.put("status", "READY");
        sync.put("contiguousSequence", 1L);
        sync.put("pendingThrough", 1L);

        var out = new LinkedHashMap<String, Object>();
        out.put("performanceMode", "COMBINED");
        out.put("licenseClass", license);
        out.put("bankVersion", resolvedBank);
        out.put("module", "SIMULATION");
        out.put("progressScope", "USER_BANK_VERSION_SHARED_LICENSES");
        out.put("achievementScope", "DTS_SIMULATION_120_V1");
        out.put("asOf", now);
        out.put("dataStatus", "READY");
        out.put("simulationReady", true);
        out.put("sourceWatermark", 1L);
        out.put("syncStatus", sync);
        out.put("totalScenarios", totalAll);
        out.put("practicedScenarios", practicedAll);
        out.put("completionPercent", percent(practicedAll, totalAll));
        out.put("perfectScenarios", perfectAll);
        out.put("needReviewCount", needReviewAll);
        out.put("bookmarkedScenarios", bookmarkAll);
        out.put("bookmarkCount", bookmarkAll);
        out.put("status", status(practicedAll, totalAll));
        out.put("chapters", chapterRows);
        return out;
    }

    private static int percent(int count, int total) {
        return total <= 0 ? 0 : Math.round(count * 100f / total);
    }

    private static String status(int practiced, int total) {
        if (practiced <= 0) return "NOT_STARTED";
        return (total > 0 && practiced >= total) ? "COMPLETED" : "IN_PROGRESS";
    }

    private record BestAttempt(Integer bestScore, Instant lastStudiedAt) {}
}
