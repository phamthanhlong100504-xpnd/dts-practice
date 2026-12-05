package com.dts.practice.learning;

import com.dts.practice.simulation.SimulationBank;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DTS_SIMULATION_CATALOG_PROOF", matches=".+")
class SimulationLearningCatalogProofTest {
    @Test
    void independentlyRecomputesAllApprovedCatalogCandidateDigests() throws Exception {
        var json = new ObjectMapper();
        var data = json.readTree(Path.of(System.getenv("DTS_SIMULATION_CATALOG_PROOF")).toFile());
        var items = data.path("items");
        assertEquals(120,items.size());
        int count = 0;
        for (var row : items) {
            var scenario = new SimulationBank.Scenario(UUID.fromString(row.path("scenarioId").asText()),
                    row.path("scenarioNumber").intValue(), row.path("chapterId").intValue(),
                    row.path("title").asText(null),row.path("durationMs").intValue(),null,null,
                    row.path("hazardSign").asText(null),row.path("recognitionTip").asText(null),
                    json.treeToValue(row.path("scoringTimeline"),SimulationBank.Timeline.class),
                    new SimulationBank.Asset(null,null,row.path("videoSha256").asText(),null,null),null);
            var timeline = scenario.scoringTimeline();
            Map<String,Object> facts = Map.of("t5StartMs",timeline.t5StartMs(),"t4StartMs",timeline.t4StartMs(),
                    "t3StartMs",timeline.t3StartMs(),"t2StartMs",timeline.t2StartMs(),
                    "t1StartMs",timeline.t1StartMs(),"t0EndMs",timeline.t0EndMs());
            assertEquals(row.path("expectedCatalogHash").asText(),SimulationLearningCatalogProof.digest(
                    scenario,data.path("scoringVersion").asText(),facts),"Scenario "+scenario.scenarioNumber());
            count++;
        }
        assertEquals(120,count);
        System.out.println("PASS Simulation Catalog candidate digests: 120/120");
    }
}
