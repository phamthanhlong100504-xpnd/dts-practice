package com.dts.practice.simulation.repository;

import com.dts.practice.client.ProgressSyncClient;
import com.dts.practice.client.SimulationProgressItemDto;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.dts.practice.simulation.model.SimulationReviewModel.CompletedStats;
import com.dts.practice.simulation.model.SimulationBank;
import com.dts.practice.simulation.service.SimulationProgressSyncService;

@Repository
public class SimulationReviewRepository {
    private final JdbcTemplate jdbc;
    private final ProgressSyncClient progressSyncClient;
    private final SimulationProgressSyncService progressSyncService;

    @Autowired
    public SimulationReviewRepository(
            JdbcTemplate jdbc,
            @org.springframework.lang.Nullable ProgressSyncClient progressSyncClient,
            @org.springframework.lang.Nullable SimulationProgressSyncService progressSyncService
    ) {
        this.jdbc = jdbc;
        this.progressSyncClient = progressSyncClient;
        this.progressSyncService = progressSyncService;
    }

    public SimulationReviewRepository(JdbcTemplate jdbc) {
        this(jdbc, null, null);
    }

    public Map<UUID, CompletedStats> completed(UUID user, SimulationBank.Snapshot bank) {
        if (progressSyncService != null && progressSyncClient != null
                && progressSyncService.isReadFromProgressEnabled(user, bank.bankVersion())) {
            Optional<List<SimulationProgressItemDto>> remote = progressSyncClient.getSimulationProgress(user, bank.bankVersion());
            if (remote.isPresent()) {
                var projected = new HashMap<UUID, CompletedStats>();
                for (SimulationProgressItemDto item : remote.get()) {
                    if (item.completedAttemptCount() > 0
                            && item.bestScore() != null
                            && Objects.equals(bank.scoringVersion(), item.scoringVersion())
                            && Objects.equals(bank.manifestSha256(), item.manifestSha256())) {
                        projected.put(item.scenarioId(), new CompletedStats(item.completedAttemptCount(), item.bestScore()));
                    }
                }
                return projected;
            }
        }
        var result = new HashMap<UUID, CompletedStats>();
        jdbc.query("""
                SELECT scenario_id, count(*) AS total, max(score) AS best
                FROM simulation_attempts
                WHERE user_id=? AND bank_version=? AND scoring_version=? AND manifest_sha256=?
                  AND status='COMPLETED'
                GROUP BY scenario_id
                """, (org.springframework.jdbc.core.RowCallbackHandler) row ->
                result.put(row.getObject(1, UUID.class), new CompletedStats(row.getInt(2), row.getInt(3))),
                user, bank.bankVersion(), bank.scoringVersion(), bank.manifestSha256());
        return result;
    }

    public Set<UUID> bookmarks(UUID user, String bank) {
        if (progressSyncService != null && progressSyncClient != null
                && progressSyncService.isReadFromProgressEnabled(user, bank)) {
            Optional<List<SimulationProgressItemDto>> remote = progressSyncClient.getSimulationProgress(user, bank);
            if (remote.isPresent()) {
                var marks = new HashSet<UUID>();
                for (SimulationProgressItemDto item : remote.get()) {
                    if (item.bookmarked()) {
                        marks.add(item.scenarioId());
                    }
                }
                return marks;
            }
        }
        return new HashSet<>(jdbc.queryForList(
                "SELECT scenario_id FROM simulation_bookmarks WHERE user_id=? AND bank_version=?",
                UUID.class, user, bank));
    }
}
