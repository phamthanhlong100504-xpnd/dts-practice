package com.dts.practice.simulation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.dts.practice.simulation.model.SimulationBank;
import com.dts.practice.simulation.security.SimulationAccess;
import com.dts.practice.simulation.service.SimulationBankClient;
import com.dts.practice.simulation.service.SimulationLearningProgressService;

@ExtendWith(MockitoExtension.class)
class SimulationLearningProgressServiceTest {

    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private SimulationBankClient banks;
    @Mock
    private SimulationAccess access;

    @Test
    void computesReadyOverviewDirectlyFromPracticeTables() {
        UUID userId = UUID.randomUUID();
        UUID scenarioId = UUID.randomUUID();
        var chapter = new SimulationBank.Chapter(1, "Chương 1", 1);
        var scenario = new SimulationBank.Scenario(scenarioId, 1, 1, "Tình huống 1", 30000, null, null, null, null, null, null, null);
        var snapshot = new SimulationBank.Snapshot("sim-v1", "1", "1", "1", "a", "b", "c", List.of(chapter), List.of(scenario));

        when(access.read(false)).thenReturn(new SimulationAccess.Actor(userId, "user"));
        when(banks.current()).thenReturn(snapshot);
        doNothing().when(jdbc).query(contains("FROM simulation_attempts"), any(RowCallbackHandler.class), eq(userId), eq("sim-v1"));
        when(jdbc.queryForList(contains("FROM simulation_bookmarks"), eq(UUID.class), eq(userId), eq("sim-v1")))
                .thenReturn(List.of(scenarioId));

        var service = new SimulationLearningProgressService(jdbc, banks, access);
        Map<String, Object> result = service.overview("B", null);

        assertEquals("READY", result.get("dataStatus"));
        assertEquals("B", result.get("licenseClass"));
        assertEquals("sim-v1", result.get("bankVersion"));
        assertEquals(1, result.get("totalScenarios"));
        assertEquals(0, result.get("practicedScenarios"));
        assertEquals(1, result.get("bookmarkedScenarios"));
        assertEquals("NOT_STARTED", result.get("status"));
    }
}
