package com.dts.practice.simulation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Presentation names saved beside the canonical video and scoring data at attempt creation. */
final class SimulationAttemptSnapshot {
    private SimulationAttemptSnapshot() { }

    static String encode(ObjectMapper json, SimulationBank.Scenario scenario, String displayTitle, String displayChapterName) {
        ObjectNode value = json.valueToTree(scenario);
        if (displayTitle != null && !displayTitle.equals(scenario.title())) value.put("displayTitle", displayTitle);
        if (displayChapterName != null) value.put("displayChapterName", displayChapterName);
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode simulation attempt", e);
        }
    }
}
