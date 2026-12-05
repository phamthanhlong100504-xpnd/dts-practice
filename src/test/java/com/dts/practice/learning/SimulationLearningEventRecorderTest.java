package com.dts.practice.learning;

import com.dts.practice.simulation.SimulationBank;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SimulationLearningEventRecorderTest {
    @SuppressWarnings("unchecked")
    @Test
    void recordsOneAttemptAndUsesPositionKeysForAnExam() throws Exception {
        var outbox = mock(LearningEventOutbox.class);
        var recorder = new SimulationLearningEventRecorder(outbox);
        var scenario = new SimulationBank.Scenario(UUID.randomUUID(),1,1,"Fixture",1000,null,null,
                "Fixture hazard","Fixture tip",new SimulationBank.Timeline(100,200,300,400,500,600),
                new SimulationBank.Asset("asset.mp4","video/mp4","a".repeat(64),1000,1000),null);
        var time = Instant.parse("2026-12-04T00:00:00Z");
        UUID session = UUID.randomUUID(), user = UUID.randomUUID();
        String bank = "fixture-simulation", scoring = "fixture-scoring", manifest = "b".repeat(64);
        recorder.record(session,user,"B",bank,scoring,manifest,time,false,
                List.of(new SimulationLearningEventRecorder.Position(1,scenario,0,null)));
        recorder.record(session,user,"B",bank,scoring,manifest,time,true,IntStream.rangeClosed(1,10)
                .mapToObj(i -> new SimulationLearningEventRecorder.Position(i,scenario,5,100)).toList());
        var payload=(ArgumentCaptor<Map<String,Object>>)(ArgumentCaptor<?>)ArgumentCaptor.forClass(Map.class);
        verify(outbox).enqueue(any(UUID.class),eq("simulation-attempt:"+session),eq(user),eq(session),
                eq("SIMULATION_ATTEMPT"),eq(time),payload.capture());
        var json = new ObjectMapper();
        var attempt=json.readTree(LearningEventCodec.encode(payload.getValue()));
        assertEquals(0,attempt.path("items").get(0).path("score").intValue());
        assertTrue(attempt.path("items").get(0).path("responseMs").isNull());
        var exam=(ArgumentCaptor<Map<String,Object>>)(ArgumentCaptor<?>)ArgumentCaptor.forClass(Map.class);
        verify(outbox).enqueue(any(UUID.class),eq("simulation-exam:"+session),eq(user),eq(session),
                eq("SIMULATION_EXAM_POSITION"),eq(time),exam.capture());
        var result=json.readTree(LearningEventCodec.encode(exam.getValue()));
        assertEquals(10,result.path("manifest").path("expectedCount").intValue());
        assertEquals("simulation-exam:"+session+":position:10",
                result.path("items").get(9).path("sourceOutcomeKey").asText());
        assertTrue(result.path("items").get(9).path("outcome").isMissingNode());
    }
}
