package com.dts.practice.learning;

import com.dts.practice.simulation.SimulationBank;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@ConditionalOnProperty(name = "practice.learning-events.enabled", havingValue = "true")
public class SimulationLearningEventRecorder {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(SimulationLearningEventRecorder.class);
    private final LearningEventOutbox outbox;

    public SimulationLearningEventRecorder(LearningEventOutbox outbox) {
        this.outbox = outbox;
    }

    public record Position(int number, SimulationBank.Scenario scenario, int score, Integer responseMs) {}

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(UUID sessionId, UUID userId, String license, String bank, String scoring, String manifestHash,
                       Instant completed, boolean exam, List<Position> positions) {
        if (sessionId == null || userId == null || completed == null || license == null || bank == null
                || scoring == null || manifestHash == null || !manifestHash.matches("[0-9a-f]{64}")
                || positions.size() != (exam ? 10 : 1)
                || positions.stream().anyMatch(p -> p.scenario() == null || p.scenario().scenarioId() == null
                    || p.scenario().scoringTimeline() == null || p.scenario().video() == null
                    || p.scenario().video().sha256() == null)) {
            LOG.warn("Simulation learning result was not queued because source facts are incomplete");
            return;
        }
        String sourceType = exam ? "SIMULATION_EXAM_POSITION" : "SIMULATION_ATTEMPT";
        String key = (exam ? "simulation-exam:" : "simulation-attempt:") + sessionId;
        UUID eventId = UUID.nameUUIDFromBytes(("dts-practice:learning:" + key).getBytes(StandardCharsets.UTF_8));
        String at = completed.plusNanos(500).truncatedTo(ChronoUnit.MICROS).toString();
        var items = new ArrayList<Map<String, Object>>();
        var expected = new ArrayList<Map<String, Object>>();
        for (Position position : positions) {
            var scenario = position.scenario();
            var t = scenario.scoringTimeline();
            Map<String, Object> timeline = Map.of("t5StartMs",t.t5StartMs(),"t4StartMs",t.t4StartMs(),
                    "t3StartMs",t.t3StartMs(),"t2StartMs",t.t2StartMs(),"t1StartMs",t.t1StartMs(),"t0EndMs",t.t0EndMs());
            var sourceFacts = Map.ofEntries(
                    Map.entry("scenarioId", scenario.scenarioId().toString()), Map.entry("scenarioNumber", scenario.scenarioNumber()),
                    Map.entry("chapterId", scenario.chapterId()), Map.entry("durationMs", scenario.durationMs()),
                    Map.entry("scoringTimeline",timeline), Map.entry("scoringVersion",scoring),
                    Map.entry("manifestSha256",manifestHash), Map.entry("videoSha256",scenario.video().sha256()));
            var item = new java.util.TreeMap<String, Object>();
            item.put("sourceOutcomeKey", key + (exam ? ":position:" + position.number() : ""));
            item.put("sourceRevision", 1);
            item.put("operation", "UPSERT");
            item.put("finalizedAt", at);
            item.put("scenarioId", scenario.scenarioId().toString());
            item.put("scenarioNumber", scenario.scenarioNumber());
            item.put("position", position.number());
            item.put("score", position.score());
            item.put("responseRecorded", position.responseMs() != null);
            item.put("responseMs", position.responseMs());
            item.put("durationMs", scenario.durationMs());
            item.put("scoringTimeline", timeline);
            item.put("sourceContentHashSchema", "PRACTICE_SIMULATION_SNAPSHOT_V1");
            item.put("sourceContentHash", LearningEventCodec.sha256(sourceFacts));
            item.put("catalogHashSchema", SimulationLearningCatalogProof.SCHEMA);
            item.put("catalogContentHash", SimulationLearningCatalogProof.digest(scenario,scoring,timeline));
            item.put("independence", "UNKNOWN");
            items.add(item);
            expected.add(Map.of("sourceOutcomeKey",item.get("sourceOutcomeKey"),
                    "sourceRevision",1,"itemHash",LearningEventCodec.sha256(item)));
        }
        var covered = Map.of("expectedCount",items.size(),"items",expected);
        var manifest = Map.of("expectedCount",items.size(),"items",expected,"checksum",LearningEventCodec.sha256(covered));
        var payload = Map.ofEntries(
                Map.entry("eventId",eventId.toString()), Map.entry("schemaVersion",2),
                Map.entry("eventType","RESULT_FINALIZED"), Map.entry("sourceService","dts-practice"),
                Map.entry("occurredAt",at), Map.entry("userId",userId.toString()),
                Map.entry("licenseClass",license), Map.entry("domain","SIMULATION"), Map.entry("bankVersion",bank),
                Map.entry("scoringVersion",scoring), Map.entry("manifestSha256",manifestHash),
                Map.entry("resultKey",key), Map.entry("sourceType",sourceType), Map.entry("sourceSessionId",sessionId.toString()),
                Map.entry("operation","FINALIZE"), Map.entry("items",items), Map.entry("manifest",manifest));
        outbox.enqueue(eventId,key,userId,sessionId,sourceType,completed,payload);
    }
}
