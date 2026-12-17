package com.dts.practice.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ExamMatrixTest {
    @Test
    void loadsAllFifteenLicenseClasses() {
        assertEquals(Set.of("A1", "A", "B1", "B", "C1", "C",
                "D1", "D2", "D", "BE", "C1E", "CE", "D1E", "D2E", "DE"),
                ExamMatrix.supportedClasses());
    }

    @Test
    void motorcycleAndB1UseOnePooledOrdinaryQuestion() {
        for (String license : List.of("A1", "A", "B1")) {
            assertRule(license, 25, 19, license.equals("A1") ? 21 : 23,
                    Map.of(1, 8, 2, 1, 3, 1, 5, 8, 6, 6));
            var rule = ExamMatrix.forClass(license);
            assertEquals(List.of(3, 4), rule.chaptersFor(3));
            assertFalse(rule.ordinaryByChapter().containsKey(4));
        }
    }

    @Test
    void carAndHeavyVehicleQuotasMatchPolicy() {
        assertRule("B", 30, 20, 27, Map.of(1, 8, 2, 1, 3, 1, 4, 1, 5, 9, 6, 9));
        assertRule("C1", 35, 22, 32, Map.of(1, 10, 2, 1, 3, 2, 4, 1, 5, 10, 6, 10));
        assertRule("C", 40, 24, 36, Map.of(1, 10, 2, 1, 3, 2, 4, 1, 5, 14, 6, 11));
        for (String license : List.of("D1", "D2", "D", "BE", "C1E", "CE", "D1E", "D2E", "DE")) {
            assertRule(license, 45, 26, 41, Map.of(1, 10, 2, 1, 3, 2, 4, 1, 5, 16, 6, 14));
        }
        for (String license : List.of("B", "C1", "C", "D1", "D2", "D", "BE",
                "C1E", "CE", "D1E", "D2E", "DE")) {
            var rule = ExamMatrix.forClass(license);
            for (int chapter = 1; chapter <= 6; chapter++) {
                assertEquals(List.of(chapter), rule.chaptersFor(chapter));
            }
        }
    }

    private void assertRule(String license, int total, int duration, int passing,
                            Map<Integer, Integer> quotas) {
        var rule = ExamMatrix.forClass(license);
        assertEquals(total, rule.totalQuestions(), license);
        assertEquals(duration, rule.durationMinutes(), license);
        assertEquals(passing, rule.requiredCorrect(), license);
        assertEquals(quotas, rule.ordinaryByChapter(), license);
        assertEquals(total - 1, quotas.values().stream().mapToInt(Integer::intValue).sum());
    }
}
