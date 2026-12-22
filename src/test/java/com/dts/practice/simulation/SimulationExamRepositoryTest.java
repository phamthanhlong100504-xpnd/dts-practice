package com.dts.practice.simulation;

import com.dts.practice.simulation.model.SimulationExamModel.Policy;
import com.dts.practice.simulation.model.SimulationExamModel.Result;
import com.dts.practice.simulation.model.SimulationExamModel.ResultItem;
import com.dts.practice.simulation.model.SimulationExamModel.Row;
import com.dts.practice.simulation.model.SimulationExamModel.Scope;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import com.dts.practice.simulation.exception.SimulationExamFailure;
import com.dts.practice.simulation.repository.SimulationExamRepository;

class SimulationExamRepositoryTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    private static Row sampleRow(UUID sessionId, UUID userId, Instant completedAt) {
        Row row = new Row();
        row.id = sessionId;
        row.user = userId;
        row.license = "B";
        row.bank = "sim-v1";
        row.scoring = "scoring-v1";
        row.policyVersion = "SIM_RANDOM_V1";
        row.passingScore = 35;
        row.completed = completedAt;
        return row;
    }

    private static Result sampleResult(UUID sessionId, UUID userId, Instant completedAt) {
        return new Result(
                new Scope(userId, "B", "sim-v1"),
                sessionId,
                "RANDOM",
                "COMPLETED",
                "sim-v1",
                "scoring-v1",
                new Policy(10, 5, 50, 35, "SIM_RANDOM_V1"),
                10,
                10,
                40,
                50,
                35,
                true,
                "PASSED",
                completedAt.minusSeconds(120),
                completedAt,
                List.of(new ResultItem(1, 5, 5))
        );
    }

    @Test
    void usesEmbeddedSessionColumnsWhenResultJsonColumnExists() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class))).thenReturn(true);
        SimulationExamRepository repo = new SimulationExamRepository(jdbc, mapper);

        UUID sessionId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-03T02:00:00Z");
        Row row = sampleRow(sessionId, userId, now);
        Result expected = sampleResult(sessionId, userId, now);

        repo.result(row, expected);

        ArgumentCaptor<String> updateSql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(
                updateSql.capture(),
                eq(40),
                eq(35),
                eq("SIM_RANDOM_V1"),
                eq(true),
                eq("PASSED"),
                anyString(),
                eq(Timestamp.from(now)),
                eq(sessionId),
                eq(userId)
        );
        assertTrue(updateSql.getValue().startsWith("UPDATE simulation_exam_sessions SET "));
        assertFalse(updateSql.getValue().contains("simulation_exam_results"));

        String encoded = mapper.writeValueAsString(expected);
        when(jdbc.query(anyString(), any(RowMapper.class), eq(sessionId))).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            RowMapper<Result> rowMapper = inv.getArgument(1);
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getString(1)).thenReturn(encoded);
            return List.of(rowMapper.mapRow(rs, 0));
        });
        assertEquals(expected, repo.result(sessionId));

        ArgumentCaptor<String> selectSql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(selectSql.capture(), any(RowMapper.class), eq(sessionId));
        assertTrue(selectSql.getValue().contains("FROM simulation_exam_sessions"));
        assertFalse(selectSql.getValue().contains("simulation_exam_results"));
    }

    @Test
    void queriesLatestPresetsDirectlyFromSessionsWithoutViewJoin() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class))).thenReturn(true);
        SimulationExamRepository repo = new SimulationExamRepository(jdbc, mapper);

        UUID userId = UUID.randomUUID();
        repo.latestPresets(userId);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), any(org.springframework.jdbc.core.RowCallbackHandler.class), eq(userId));
        assertTrue(sql.getValue().contains("FROM simulation_exam_sessions s"));
        assertFalse(sql.getValue().contains("simulation_exam_results"));
    }

    @Test
    void fallsBackToLegacyViewOnlyOnPreV39Schemas() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class))).thenReturn(false);
        SimulationExamRepository repo = new SimulationExamRepository(jdbc, mapper);

        UUID sessionId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-03T02:00:00Z");
        Row row = sampleRow(sessionId, userId, now);
        Result expected = sampleResult(sessionId, userId, now);

        repo.result(row, expected);

        ArgumentCaptor<String> insertSql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(
                insertSql.capture(),
                eq(sessionId),
                eq(40),
                eq(35),
                eq("SIM_RANDOM_V1"),
                eq(true),
                eq("PASSED"),
                anyString(),
                eq(Timestamp.from(now))
        );
        assertTrue(insertSql.getValue().startsWith("INSERT INTO simulation_exam_results("));

        when(jdbc.query(anyString(), any(RowMapper.class), eq(sessionId))).thenReturn(List.of());
        SimulationExamFailure failure = assertThrows(SimulationExamFailure.class, () -> repo.result(sessionId));
        assertEquals("NOT_COMPLETED", failure.code);
    }
}
