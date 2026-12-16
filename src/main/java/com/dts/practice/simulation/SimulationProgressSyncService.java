package com.dts.practice.simulation;

import com.dts.practice.client.ProgressSyncClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@Lazy(false)
public class SimulationProgressSyncService {

    private static final int BACKFILL_BATCH_SIZE = 200;

    private final JdbcTemplate jdbc;
    private final ProgressSyncClient progressSyncClient;
    private final SimulationBankClient bankClient;
    private final boolean syncEnabled;
    private final boolean readFromProgress;
    private final Set<UserBankScope> dirtyScopes = ConcurrentHashMap.newKeySet();

    @Autowired
    public SimulationProgressSyncService(
            JdbcTemplate jdbc,
            ProgressSyncClient progressSyncClient,
            SimulationBankClient bankClient,
            @Value("${simulation.progress-sync.enabled:true}") boolean syncEnabled,
            @Value("${simulation.progress-sync.read-from-progress:true}") boolean readFromProgress
    ) {
        this.jdbc = jdbc;
        this.progressSyncClient = progressSyncClient;
        this.bankClient = bankClient;
        this.syncEnabled = syncEnabled;
        this.readFromProgress = readFromProgress;
    }

    public boolean isReadFromProgressEnabled(UUID userId, String bankVersion) {
        if (!syncEnabled || !readFromProgress || progressSyncClient == null || userId == null || bankVersion == null) {
            return false;
        }
        return !dirtyScopes.contains(new UserBankScope(userId, bankVersion));
    }

    public boolean isDirty(UUID userId, String bankVersion) {
        return userId != null && bankVersion != null && dirtyScopes.contains(new UserBankScope(userId, bankVersion));
    }

    public void syncAttemptCompletedAfterCommit(SimulationLearningModel.Row row, Instant completedAt) {
        if (!syncEnabled || progressSyncClient == null || row == null || row.user == null || row.bank == null) {
            return;
        }
        Instant occurredAt = completedAt != null ? completedAt : Instant.now();
        UserBankScope scope = new UserBankScope(row.user, row.bank);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventId", UUID.randomUUID());
        payload.put("eventType", "SIMULATION_ATTEMPT_COMPLETED");
        payload.put("schemaVersion", 1);
        payload.put("source", "dts-practice");
        payload.put("eventSequence", System.currentTimeMillis());
        payload.put("userId", row.user);
        payload.put("licenseClass", row.license);
        payload.put("bankVersion", row.bank);
        payload.put("scoringVersion", row.scoring);
        payload.put("manifestSha256", row.manifest);
        payload.put("scenarioId", row.scenarioId);
        payload.put("scenarioNumber", row.number);
        payload.put("chapterId", row.chapter);
        payload.put("score", row.score);
        payload.put("occurredAt", occurredAt);

        runAfterCommit(() -> dispatchSingle(scope, payload));
    }

    public void syncBookmarkChangedAfterCommit(
            UUID userId,
            String licenseClass,
            SimulationBank.Snapshot bank,
            SimulationBank.Scenario scenario,
            boolean bookmarked,
            Instant updatedAt
    ) {
        if (!syncEnabled || progressSyncClient == null || userId == null || bank == null || scenario == null) {
            return;
        }
        Instant occurredAt = updatedAt != null ? updatedAt : Instant.now();
        UserBankScope scope = new UserBankScope(userId, bank.bankVersion());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventId", UUID.randomUUID());
        payload.put("eventType", "SIMULATION_BOOKMARK_CHANGED");
        payload.put("schemaVersion", 1);
        payload.put("source", "dts-practice");
        payload.put("eventSequence", System.currentTimeMillis());
        payload.put("userId", userId);
        payload.put("licenseClass", licenseClass);
        payload.put("bankVersion", bank.bankVersion());
        payload.put("scoringVersion", bank.scoringVersion());
        payload.put("manifestSha256", bank.manifestSha256());
        payload.put("scenarioId", scenario.scenarioId());
        payload.put("scenarioNumber", scenario.scenarioNumber());
        payload.put("chapterId", scenario.chapterId());
        payload.put("bookmarked", bookmarked);
        payload.put("occurredAt", occurredAt);

        runAfterCommit(() -> dispatchSingle(scope, payload));
    }

    @Scheduled(fixedDelayString = "${simulation.progress-sync.reconcile-ms:60000}")
    public void reconcileDirtyAndRecent() {
        if (!syncEnabled || progressSyncClient == null || jdbc == null) {
            return;
        }
        try {
            Set<UserBankScope> toReconcile = new LinkedHashSet<>(dirtyScopes);

            List<UserBankScope> recentScopes = jdbc.query("""
                    SELECT DISTINCT user_id, bank_version FROM (
                        SELECT user_id, bank_version
                        FROM simulation_attempts
                        WHERE status = 'COMPLETED'
                          AND completed_at >= NOW() - INTERVAL '15 minutes'
                        UNION
                        SELECT user_id, bank_version
                        FROM simulation_bookmarks
                        WHERE updated_at >= NOW() - INTERVAL '15 minutes'
                    ) recent
                    """,
                    (rs, rowNum) -> new UserBankScope(rs.getObject("user_id", UUID.class), rs.getString("bank_version")));
            toReconcile.addAll(recentScopes);

            if (toReconcile.isEmpty()) {
                return;
            }

            Map<String, SimulationBank.Snapshot> bankCache = new HashMap<>();
            for (UserBankScope scope : toReconcile) {
                List<Map<String, Object>> items = aggregateScope(scope.userId(), scope.bankVersion(), bankCache);
                if (items.isEmpty()) {
                    dirtyScopes.remove(scope);
                    continue;
                }
                if (sendBatches(items) == 0) {
                    dirtyScopes.remove(scope);
                } else {
                    dirtyScopes.add(scope);
                }
            }
        } catch (Exception ex) {
            log.warn("Simulation progress reconciliation tick failed: {}", ex.getMessage());
        }
    }

    public Map<String, Object> backfillAll() {
        if (progressSyncClient == null || jdbc == null) {
            return Map.of("totalScopes", 0, "totalRows", 0, "failedBatches", 0);
        }
        List<UserBankScope> scopes = jdbc.query("""
                SELECT DISTINCT user_id, bank_version FROM (
                    SELECT user_id, bank_version FROM simulation_attempts WHERE status = 'COMPLETED'
                    UNION
                    SELECT user_id, bank_version FROM simulation_bookmarks
                ) all_scopes
                ORDER BY bank_version, user_id
                """,
                (rs, rowNum) -> new UserBankScope(rs.getObject("user_id", UUID.class), rs.getString("bank_version")));

        Map<String, SimulationBank.Snapshot> bankCache = new HashMap<>();
        int totalRows = 0;
        int failedBatches = 0;

        for (UserBankScope scope : scopes) {
            List<Map<String, Object>> items = aggregateScope(scope.userId(), scope.bankVersion(), bankCache);
            totalRows += items.size();
            int failed = sendBatches(items);
            failedBatches += failed;
            if (failed == 0) {
                dirtyScopes.remove(scope);
            } else {
                dirtyScopes.add(scope);
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalScopes", scopes.size());
        summary.put("totalRows", totalRows);
        summary.put("failedBatches", failedBatches);
        summary.put("completedAt", Instant.now());
        log.info("Simulation progress backfill finished: {}", summary);
        return summary;
    }

    private void dispatchSingle(UserBankScope scope, Map<String, Object> payload) {
        boolean ok = progressSyncClient.pushSimulationProgress(payload);
        if (!ok) {
            dirtyScopes.add(scope);
        }
    }

    private static void runAfterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private List<Map<String, Object>> aggregateScope(
            UUID userId,
            String bankVersion,
            Map<String, SimulationBank.Snapshot> bankCache
    ) {
        Map<UUID, AggregateRow> byScenario = new LinkedHashMap<>();

        jdbc.query("""
                SELECT scenario_id,
                       MAX(scenario_number) AS scenario_number,
                       MAX(chapter_id) AS chapter_id,
                       (ARRAY_AGG(scoring_version ORDER BY completed_at DESC, attempt_sequence DESC))[1] AS scoring_version,
                       (ARRAY_AGG(manifest_sha256 ORDER BY completed_at DESC, attempt_sequence DESC))[1] AS manifest_sha256,
                       (ARRAY_AGG(license_class ORDER BY completed_at DESC, attempt_sequence DESC))[1] AS last_license_class,
                       MAX(score) AS best_score,
                       COUNT(*)::integer AS completed_count,
                       MAX(completed_at) AS last_studied_at
                FROM simulation_attempts
                WHERE user_id = ?
                  AND bank_version = ?
                  AND status = 'COMPLETED'
                GROUP BY scenario_id
                """,
                rs -> {
                    UUID scenarioId = rs.getObject("scenario_id", UUID.class);
                    Timestamp studiedTs = rs.getTimestamp("last_studied_at");
                    AggregateRow row = new AggregateRow();
                    row.scenarioId = scenarioId;
                    row.scenarioNumber = rs.getInt("scenario_number");
                    row.chapterId = rs.getInt("chapter_id");
                    row.scoringVersion = rs.getString("scoring_version");
                    row.manifestSha256 = rs.getString("manifest_sha256");
                    row.lastLicenseClass = rs.getString("last_license_class");
                    row.bestScore = rs.getObject("best_score") != null ? rs.getInt("best_score") : null;
                    row.completedCount = rs.getInt("completed_count");
                    row.lastStudiedAt = studiedTs != null ? studiedTs.toInstant() : null;
                    byScenario.put(scenarioId, row);
                },
                userId, bankVersion);

        Map<UUID, Instant> bookmarks = new LinkedHashMap<>();
        jdbc.query("""
                SELECT scenario_id, updated_at
                FROM simulation_bookmarks
                WHERE user_id = ?
                  AND bank_version = ?
                """,
                rs -> {
                    Timestamp ts = rs.getTimestamp("updated_at");
                    bookmarks.put(rs.getObject("scenario_id", UUID.class), ts != null ? ts.toInstant() : Instant.now());
                },
                userId, bankVersion);

        SimulationBank.Snapshot bank = null;
        if (!bookmarks.isEmpty()) {
            for (Map.Entry<UUID, Instant> entry : bookmarks.entrySet()) {
                AggregateRow row = byScenario.get(entry.getKey());
                if (row != null) {
                    row.bookmarked = true;
                    row.bookmarkedAt = entry.getValue();
                    continue;
                }
                if (bank == null) {
                    bank = loadBankSafe(bankVersion, bankCache);
                }
                if (bank != null) {
                    SimulationBank.Scenario matched = bank.scenarios().stream()
                            .filter(s -> s.scenarioId().equals(entry.getKey()))
                            .findFirst()
                            .orElse(null);
                    if (matched != null) {
                        AggregateRow bmRow = new AggregateRow();
                        bmRow.scenarioId = matched.scenarioId();
                        bmRow.scenarioNumber = matched.scenarioNumber();
                        bmRow.chapterId = matched.chapterId();
                        bmRow.scoringVersion = bank.scoringVersion();
                        bmRow.manifestSha256 = bank.manifestSha256();
                        bmRow.bookmarked = true;
                        bmRow.bookmarkedAt = entry.getValue();
                        byScenario.put(matched.scenarioId(), bmRow);
                    }
                }
            }
        }

        List<Map<String, Object>> result = new ArrayList<>(byScenario.size());
        for (AggregateRow row : byScenario.values()) {
            if (row.scenarioNumber < 1 || row.scenarioNumber > 120 || row.chapterId < 1 || row.chapterId > 6) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("userId", userId);
            item.put("bankVersion", bankVersion);
            item.put("scenarioId", row.scenarioId);
            item.put("scenarioNumber", row.scenarioNumber);
            item.put("chapterId", row.chapterId);
            item.put("scoringVersion", row.scoringVersion);
            item.put("manifestSha256", row.manifestSha256);
            item.put("lastLicenseClass", row.lastLicenseClass);
            item.put("bestScore", row.bestScore);
            item.put("completedAttemptCount", row.completedCount);
            item.put("bookmarked", row.bookmarked);
            item.put("bookmarkedAt", row.bookmarkedAt);
            item.put("lastStudiedAt", row.lastStudiedAt);
            result.add(item);
        }
        return result;
    }

    private SimulationBank.Snapshot loadBankSafe(String bankVersion, Map<String, SimulationBank.Snapshot> cache) {
        if (cache.containsKey(bankVersion)) {
            return cache.get(bankVersion);
        }
        if (bankClient == null) {
            return null;
        }
        try {
            SimulationBank.Snapshot snapshot = bankClient.load(bankVersion);
            cache.put(bankVersion, snapshot);
            return snapshot;
        } catch (Exception ex) {
            log.warn("Could not load simulation bank {} for bookmark backfill metadata: {}", bankVersion, ex.getMessage());
            cache.put(bankVersion, null);
            return null;
        }
    }

    private int sendBatches(List<Map<String, Object>> items) {
        int failed = 0;
        for (int i = 0; i < items.size(); i += BACKFILL_BATCH_SIZE) {
            List<Map<String, Object>> batch = items.subList(i, Math.min(items.size(), i + BACKFILL_BATCH_SIZE));
            if (!progressSyncClient.pushSimulationBackfill(batch)) {
                failed++;
            }
        }
        return failed;
    }

    private record UserBankScope(UUID userId, String bankVersion) {}

    private static final class AggregateRow {
        UUID scenarioId;
        int scenarioNumber;
        int chapterId;
        String scoringVersion;
        String manifestSha256;
        String lastLicenseClass;
        Integer bestScore;
        int completedCount;
        boolean bookmarked;
        Instant bookmarkedAt;
        Instant lastStudiedAt;
    }
}
