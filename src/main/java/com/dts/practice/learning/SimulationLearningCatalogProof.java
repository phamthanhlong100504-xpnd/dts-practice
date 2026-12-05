package com.dts.practice.learning;

import com.dts.practice.simulation.SimulationBank;
import java.util.Map;
import java.util.TreeMap;

/** The candidate catalog digest is separate from the immutable Practice snapshot digest. */
final class SimulationLearningCatalogProof {
    static final String SCHEMA = "DTS_CATALOG_SNAPSHOT_SHA256_V1_CANDIDATE";

    private SimulationLearningCatalogProof() {}

    static String digest(SimulationBank.Scenario scenario, String scoringVersion, Map<String,Object> timeline) {
        var content = new TreeMap<String,Object>();
        content.put("scenarioId",scenario.scenarioId().toString());
        content.put("scenarioNumber",scenario.scenarioNumber());
        content.put("chapterId",scenario.chapterId());
        content.put("durationMs",scenario.durationMs());
        content.put("title",scenario.title());
        content.put("hazardSign",scenario.hazardSign());
        content.put("recognitionTip",scenario.recognitionTip());
        content.put("scoringTimeline",timeline);
        content.put("videoSha256",scenario.video().sha256());
        content.put("scoringVersion",scoringVersion);
        return LearningEventCodec.sha256(Map.of("schema",SCHEMA,"domain","SIMULATION","content",content));
    }
}
