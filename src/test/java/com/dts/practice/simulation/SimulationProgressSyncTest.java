package com.dts.practice.simulation;

import com.dts.practice.client.ProgressSyncClient;
import com.dts.practice.client.SimulationProgressItemDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.dts.practice.simulation.model.SimulationLearningModel;
import com.dts.practice.simulation.repository.SimulationLearningRepository;
import com.dts.practice.simulation.repository.SimulationReviewRepository;
import com.dts.practice.simulation.service.SimulationBankClient;
import com.dts.practice.simulation.service.SimulationProgressSyncService;

class SimulationProgressSyncTest {

    @Test
    void failedPushMarksScopeDirtyAndFallsBackToLocalRead() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ProgressSyncClient client = mock(ProgressSyncClient.class);
        SimulationBankClient bankClient = mock(SimulationBankClient.class);

        UUID userId = UUID.randomUUID();
        UUID scenarioId = UUID.randomUUID();
        String bank = SimulationProgressSyncService.MP4;

        doAnswer(inv -> {
            RowCallbackHandler handler = inv.getArgument(1);
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getLong("revision")).thenReturn(1797600000000000L);
            handler.processRow(rs);
            return null;
        }).when(jdbc).query(contains("WITH learned"), any(RowCallbackHandler.class), eq(userId), eq(bank), eq(userId), eq(bank));
        when(client.pushMp4Snapshot(anyMap())).thenReturn(false);

        SimulationProgressSyncService syncService = new SimulationProgressSyncService(jdbc, client, bankClient, true, true);
        SimulationLearningModel.Row row = new SimulationLearningModel.Row();
        row.user = userId;
        row.bank = bank;
        row.scoring = "scoring-v1";
        row.manifest = "a".repeat(64);
        row.license = "B";
        row.scenarioId = scenarioId;
        row.number = 5;
        row.chapter = 1;
        row.score = 4;

        syncService.syncAttemptCompletedAfterCommit(row, Instant.now());

        verify(client).pushMp4Snapshot(anyMap());
        assertTrue(syncService.isDirty(userId, bank));
        assertFalse(syncService.isReadFromProgressEnabled(userId, bank));

        SimulationLearningRepository repo = new SimulationLearningRepository(jdbc, new ObjectMapper(), client, syncService);
        repo.stats(userId, bank);

        verify(client, never()).getSimulationProgress(any(), any());
        verify(jdbc, times(2)).query(anyString(), any(RowCallbackHandler.class), eq(userId), eq(bank));
    }

    @Test
    void cleanScopeReadsSummaryFromProgressWithoutLocalFallback() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ProgressSyncClient client = mock(ProgressSyncClient.class);
        SimulationBankClient bankClient = mock(SimulationBankClient.class);

        UUID userId = UUID.randomUUID();
        UUID scenarioId = UUID.randomUUID();
        String bank = "dts-simulation-120-video-v1";

        when(client.getSimulationProgress(userId, bank)).thenReturn(Optional.of(List.of(
                new SimulationProgressItemDto(
                        scenarioId, 5, 1, "scoring-v1", "a".repeat(64),
                        5, 2, false, true, Instant.now(), Instant.now()
                )
        )));

        SimulationProgressSyncService syncService = new SimulationProgressSyncService(jdbc, client, bankClient, true, true);
        SimulationLearningRepository repo = new SimulationLearningRepository(jdbc, new ObjectMapper(), client, syncService);

        Map<UUID, SimulationLearningModel.Stats> stats = repo.stats(userId, bank);
        assertEquals(1, stats.size());
        assertEquals(5, stats.get(scenarioId).bestScore());
        assertEquals(2, stats.get(scenarioId).completedAttemptCount());
        assertTrue(stats.get(scenarioId).bookmarked());
        verifyNoInteractions(jdbc);
    }

    @Test
    void emptyProgressResponseFallsBackToLocalReviewQueries() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ProgressSyncClient client = mock(ProgressSyncClient.class);
        SimulationBankClient bankClient = mock(SimulationBankClient.class);

        UUID userId = UUID.randomUUID();
        String bank = "dts-simulation-120-video-v1";
        when(client.getSimulationProgress(userId, bank)).thenReturn(Optional.empty());
        when(jdbc.queryForList(anyString(), eq(UUID.class), eq(userId), eq(bank))).thenReturn(List.of());

        SimulationProgressSyncService syncService = new SimulationProgressSyncService(jdbc, client, bankClient, true, true);
        SimulationReviewRepository reviewRepo = new SimulationReviewRepository(jdbc, client, syncService);

        Set<UUID> bookmarks = reviewRepo.bookmarks(userId, bank);
        assertTrue(bookmarks.isEmpty());
        verify(jdbc).queryForList(contains("FROM simulation_bookmarks"), eq(UUID.class), eq(userId), eq(bank));
    }

    @Test
    void noV1WritesAndRecoverAnEmptyScopeFromRemoteBookmarksAfterRestart() throws Exception {
        var jdbc = mock(JdbcTemplate.class);
        var client = mock(ProgressSyncClient.class);
        var service = new SimulationProgressSyncService(jdbc, client, mock(SimulationBankClient.class), true, true);
        var row = new SimulationLearningModel.Row();
        row.bank = "dts-simulation-120-video-v1";
        row.user = UUID.randomUUID();
        service.syncAttemptCompletedAfterCommit(row, Instant.now());
        verifyNoInteractions(client, jdbc);

        UUID user = row.user;
        String bank = SimulationProgressSyncService.MP4;
        when(client.mp4MarkedUsers(null)).thenReturn(List.of(user));
        doAnswer(inv -> {
            RowCallbackHandler handler = inv.getArgument(1);
            var rs = mock(java.sql.ResultSet.class);
            when(rs.getLong("revision")).thenReturn(System.currentTimeMillis() * 1000);
            handler.processRow(rs);
            return null;
        }).when(jdbc).query(contains("WITH learned"), any(RowCallbackHandler.class), eq(user), eq(bank), eq(user), eq(bank));
        when(client.pushMp4Snapshot(anyMap())).thenReturn(false, true);
        service.recoverHistory();
        assertTrue(service.isDirty(user, bank));
        service.reconcileDirtyAndRecent();
        assertFalse(service.isDirty(user, bank));
        verify(client, times(2)).pushMp4Snapshot(argThat(m -> user.equals(m.get("userId"))
                && bank.equals(m.get("bankVersion")) && List.of().equals(m.get("items"))));
    }
}
