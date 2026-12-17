package com.dts.practice.service;

import com.dts.practice.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.StreamSupport;

public final class ExamMatrix {
    private ExamMatrix() {}

    public record Rule(
            int totalQuestions,
            int durationMinutes,
            int requiredCorrect,
            Map<Integer, Integer> ordinaryByChapter,
            Map<Integer, List<Integer>> ordinaryChapterGroups
    ) {
        public Rule {
            ordinaryByChapter = Collections.unmodifiableMap(
                    new LinkedHashMap<>(ordinaryByChapter));
            Map<Integer, List<Integer>> groups = new LinkedHashMap<>();
            ordinaryChapterGroups.forEach((key, chapters) ->
                    groups.put(key, List.copyOf(chapters)));
            ordinaryChapterGroups = Collections.unmodifiableMap(groups);

            int total = 1 + ordinaryByChapter.values().stream()
                    .mapToInt(Integer::intValue).sum();
            Set<Integer> seen = new HashSet<>();
            if (total != totalQuestions
                    || durationMinutes <= 0
                    || requiredCorrect <= 0 || requiredCorrect > totalQuestions
                    || !ordinaryByChapter.keySet().equals(groups.keySet())) {
                throw new IllegalArgumentException("Invalid exam matrix: " + totalQuestions);
            }
            for (var quota : ordinaryByChapter.entrySet()) {
                List<Integer> chapters = groups.get(quota.getKey());
                if (quota.getValue() <= 0 || chapters.isEmpty()
                        || !chapters.get(0).equals(quota.getKey())) {
                    throw new IllegalArgumentException("Invalid chapter group: " + chapters);
                }
                for (int chapter : chapters) {
                    if (chapter < 1 || chapter > 6 || !seen.add(chapter)) {
                        throw new IllegalArgumentException("Invalid or repeated chapter: " + chapter);
                    }
                }
            }
        }

        // A quota key is the first chapter in its group, not necessarily
        // the only eligible chapter (A1/A/B1 pool chapters III and IV).
        public List<Integer> chaptersFor(int quotaKey) {
            List<Integer> chapters = ordinaryChapterGroups.get(quotaKey);
            if (chapters == null) {
                throw new IllegalArgumentException("Unknown quota key: " + quotaKey);
            }
            return chapters;
        }
    }

    private static final String POLICY_ID = "CSGT_2262_2025_600_V1";
    private static final String RESOURCE = "/exam-matrix-policy.json";
    private static final Set<String> EXPECTED_CLASSES = Set.of(
            "A1", "A", "B1", "B", "C1", "C", "D1", "D2",
            "D", "BE", "C1E", "CE", "D1E", "D2E", "DE");

    private static final Map<String, Rule> BY_CLASS = loadRules();

    private static Map<String, Rule> loadRules() {
        try (InputStream input = ExamMatrix.class.getResourceAsStream(RESOURCE)) {
            if (input == null) {
                throw new IllegalStateException("Missing policy: " + RESOURCE);
            }
            JsonNode policy = new ObjectMapper().readTree(input);
            if (!POLICY_ID.equals(policy.path("id").asText())
                    || !"dts-2026-600-v1".equals(policy.path("bankVersion").asText())) {
                throw new IllegalStateException("Unexpected exam matrix policy/bank version");
            }

            Map<String, Rule> rules = new LinkedHashMap<>();
            for (JsonNode profile : policy.path("profiles")) {
                if (profile.path("criticalQuestionCount").asInt() != 1) {
                    throw new IllegalStateException("Expected exactly one critical question");
                }
                Map<Integer, Integer> quotas = new LinkedHashMap<>();
                Map<Integer, List<Integer>> groups = new LinkedHashMap<>();
                for (JsonNode topic : profile.path("topics")) {
                    List<Integer> chapters = StreamSupport.stream(
                                    topic.path("sourceChapterIds").spliterator(), false)
                            .map(JsonNode::asInt).toList();
                    if (chapters.isEmpty()
                            || quotas.putIfAbsent(chapters.get(0),
                                    topic.path("questionCount").asInt()) != null) {
                        throw new IllegalStateException("Invalid topic: " + topic);
                    }
                    groups.put(chapters.get(0), chapters);
                }
                Rule rule = new Rule(profile.path("totalQuestions").asInt(),
                        profile.path("durationMinutes").asInt(),
                        profile.path("passingCorrectAnswers").asInt(), quotas, groups);
                for (JsonNode license : profile.path("licenseClasses")) {
                    if (rules.putIfAbsent(license.asText(), rule) != null) {
                        throw new IllegalStateException("Repeated license: " + license.asText());
                    }
                }
            }
            if (!rules.keySet().equals(EXPECTED_CLASSES)) {
                throw new IllegalStateException("Unexpected license classes in exam matrix");
            }
            return Collections.unmodifiableMap(rules);
        } catch (IOException ex) {
            throw new IllegalStateException("Cannot load exam matrix policy", ex);
        }
    }

    /** Identifier of the fixed, source-controlled theory matrix. */
    public static String policyId() { return POLICY_ID; }

    public static Rule forClass(String licenseClass) {
        Rule rule = BY_CLASS.get(licenseClass);

        if (rule == null) {
            throw BusinessException.badRequest(
                    "Hạng bằng không được hỗ trợ: " + licenseClass
            );
        }

        return rule;
    }

    /** Publish the source-owned display scale without copying this catalog into Result. */
    public static Set<String> supportedClasses() { return BY_CLASS.keySet(); }
}
