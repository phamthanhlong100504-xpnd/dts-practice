package com.dts.practice.simulation.service;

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
import com.dts.practice.simulation.model.SimulationBank;
import com.dts.practice.simulation.model.SimulationLearningModel;

@Slf4j
@Service
@Lazy(false)
public class SimulationProgressSyncService {

    public static final String MP4 = "dts-simulation-120-mp4-v2";

    private final JdbcTemplate jdbc;
    private final ProgressSyncClient progressSyncClient;
    private final SimulationBankClient bankClient;
    private final boolean syncEnabled;
    private final boolean readFromProgress;
    private final Map<UUID, Object> pending = new ConcurrentHashMap<>();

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
        return !isDirty(userId, bankVersion);
    }

    public boolean isDirty(UUID userId, String bankVersion) {
        return userId != null && MP4.equals(bankVersion) && pending.containsKey(userId);
    }

    public void syncAttemptCompletedAfterCommit(SimulationLearningModel.Row row, Instant completedAt) {
        if (!syncEnabled || progressSyncClient == null || row == null || row.user == null || row.bank == null) {
            return;
        }
        Instant occurredAt = completedAt != null ? completedAt : Instant.now();
        if (!MP4.equals(row.bank)) return;

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventId", row.id);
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

        runAfterCommit(() -> deliver(row.user, payload, new HashMap<>()));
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
        if (!MP4.equals(bank.bankVersion())) return;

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

        runAfterCommit(() -> deliver(userId, payload, new HashMap<>()));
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

    // The regular job repairs recent writes. The startup/hourly sweep also covers pre-V10
    // attempts, and the case where removal of the last bookmark left no local row at all.
    @Scheduled(fixedDelayString = "${simulation.progress-sync.reconcile-ms:60000}")
    public void reconcileDirtyAndRecent() {
        if (syncEnabled && jdbc != null && progressSyncClient != null) reconcile(false);
    }

    @Scheduled(initialDelayString = "${simulation.progress-sync.initial-ms:30000}",
               fixedDelayString = "${simulation.progress-sync.history-ms:3600000}")
    public void recoverHistory() {
        if (syncEnabled && jdbc != null && progressSyncClient != null) reconcile(true);
    }

    public Map<String, Object> backfillAll() {
        if (!syncEnabled || jdbc == null || progressSyncClient == null) {
            throw new IllegalStateException("Simulation synchronization disabled");
        }
        return reconcile(true);
    }

    private Map<String, Object> reconcile(boolean history) {
        Set<UUID> users = new LinkedHashSet<>(pending.keySet());
        users.addAll(jdbc.queryForList("""
                SELECT user_id FROM simulation_attempts
                 WHERE bank_version=? AND status='COMPLETED'
                   AND (? OR completed_at >= NOW() - INTERVAL '15 minutes')
                UNION
                SELECT user_id FROM simulation_bookmarks
                 WHERE bank_version=? AND (? OR updated_at >= NOW() - INTERVAL '15 minutes')
                """, UUID.class, MP4, history, MP4, history));
        int failed = 0;
        if (history) {
            try {
                UUID cursor = null;
                while (true) {
                    List<UUID> page = progressSyncClient.mp4MarkedUsers(cursor);
                    users.addAll(page);
                    if (page.size() < 200) break;
                    UUID next = page.getLast();
                    if (next.equals(cursor)) throw new IllegalStateException("Bookmark cursor stalled");
                    cursor = next;
                }
            } catch (RuntimeException ex) {
                failed++;
                log.warn("MP4 bookmark recovery incomplete ({})", ex.getClass().getSimpleName());
            }
        }
        var banks = new HashMap<String, SimulationBank.Snapshot>();
        int rows = 0;
        for (UUID user : users) {
            int result = deliver(user, null, banks);
            if (result < 0) failed++;
            else rows += result;
        }
        var summary = Map.<String, Object>of("bankVersion", MP4, "totalScopes", users.size(),
                "totalRows", rows, "failedBatches", failed, "completedAt", Instant.now());
        if (history || failed > 0) log.info("Simulation reconciliation: {}", summary);
        return summary;
    }

    private int deliver(UUID user, Map<String, Object> event, Map<String, SimulationBank.Snapshot> banks) {
        Object generation = new Object();
        pending.put(user, generation);
        try {
            var snapshot = snapshot(user, banks);
            if (event != null) snapshot.put("event", event);
            if (!progressSyncClient.pushMp4Snapshot(snapshot)) return -1;
            // Do not clear a concurrent failure just because an older send succeeded.
            pending.remove(user, generation);
            return (Integer) snapshot.get("size");
        } catch (RuntimeException ex) {
            log.warn("MP4 v2 synchronization pending ({})", ex.getClass().getSimpleName());
            return -1;
        }
    }

    // One statement = one PostgreSQL MVCC snapshot, including the absence of bookmarks.
    // Use the Practice DB clock (microseconds), never the order of HTTP delivery.
    private Map<String, Object> snapshot(UUID user, Map<String, SimulationBank.Snapshot> banks) {
        List<AggregateRow> rows = new ArrayList<>();
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("userId", user);
        snapshot.put("bankVersion", MP4);
        jdbc.query("""
                WITH learned AS (
                    SELECT scenario_id, max(scenario_number) AS num, max(chapter_id) AS chapter,
                      (array_agg(scoring_version ORDER BY completed_at DESC, attempt_sequence DESC))[1] AS scoring,
                      (array_agg(manifest_sha256 ORDER BY completed_at DESC, attempt_sequence DESC))[1] AS manifest,
                      (array_agg(license_class ORDER BY completed_at DESC, attempt_sequence DESC))[1] AS license,
                      max(score) AS best, count(*)::integer AS attempts, max(completed_at) AS studied
                    FROM simulation_attempts
                    WHERE user_id=? AND bank_version=? AND status='COMPLETED'
                    GROUP BY scenario_id
                ), marked AS (
                    SELECT scenario_id, updated_at FROM simulation_bookmarks WHERE user_id=? AND bank_version=?
                ), combined AS (
                    SELECT * FROM learned FULL JOIN marked USING (scenario_id)
                )
                SELECT (extract(epoch FROM statement_timestamp()) * 1000000)::bigint AS revision, combined.*
                FROM (VALUES (1)) anchor(n) LEFT JOIN combined ON true
                ORDER BY scenario_id
                """, rs -> {
                    snapshot.put("revision", rs.getLong("revision"));
                    UUID id = rs.getObject("scenario_id", UUID.class);
                    if (id == null) return;
                    var row = new AggregateRow();
                    row.scenarioId = id;
                    row.scenarioNumber = rs.getInt("num");
                    row.chapterId = rs.getInt("chapter");
                    row.scoringVersion = rs.getString("scoring");
                    row.manifestSha256 = rs.getString("manifest");
                    row.lastLicenseClass = rs.getString("license");
                    row.bestScore = rs.getObject("best", Integer.class);
                    row.completedCount = rs.getInt("attempts");
                    Timestamp studied = rs.getTimestamp("studied");
                    row.lastStudiedAt = studied == null ? null : studied.toInstant();
                    Timestamp mark = rs.getTimestamp("updated_at");
                    row.bookmarked = mark != null;
                    row.bookmarkedAt = mark == null ? null : mark.toInstant();
                    rows.add(row);
                }, user, MP4, user, MP4);
        if (!snapshot.containsKey("revision")) throw new IllegalStateException("Incomplete MP4 read");
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (var row : rows) {
            if (row.completedCount == 0) {
                var bank = banks.computeIfAbsent(MP4, bankClient::load);
                if (!MP4.equals(bank.bankVersion())) throw new IllegalStateException("Unexpected bank");
                var scenario = SimulationBank.scenario(bank, row.scenarioId);
                row.scenarioNumber = scenario.scenarioNumber();
                row.chapterId = scenario.chapterId();
                row.manifestSha256 = bank.manifestSha256();
                row.scoringVersion = bank.scoringVersion();
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("userId", user);
            item.put("bankVersion", MP4);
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
            items.add(item);
        }
        snapshot.put("size", items.size());
        snapshot.put("items", items);
        return snapshot;
    }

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
