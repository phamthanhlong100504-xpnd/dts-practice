package com.dts.practice.learning;

import com.dts.practice.entity.Exam;
import com.dts.practice.entity.ExamAnswer;
import com.dts.practice.enums.ExamStatus;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.StreamSupport;

record TheoryExamLearningEvent(UUID id, String resultKey, Map<String, Object> payload) {
    private static final Set<String> LICENSES = Set.of(
            "A1", "A", "B1", "B", "C1", "C", "D1", "D2", "D", "BE", "C1E", "CE", "D1E", "D2E", "DE");
    static final String CONTENT_HASH_SCHEMA = "PRACTICE_QUESTION_SNAPSHOT_V1";

    static TheoryExamLearningEvent create(Exam exam, List<ExamAnswer> answers, ObjectMapper json) {
        require(exam.getId() != null && exam.getUserId() != null && exam.getCompletedAt() != null
                && exam.getExamType() != null && LICENSES.contains(exam.getExamType())
                && exam.getBankVersion() != null && !exam.getBankVersion().isBlank(), "EXAM_IDENTITY_MISSING");
        require(exam.getStatus() == ExamStatus.COMPLETED || exam.getStatus() == ExamStatus.TIMEOUT,
                "EXAM_NOT_FINALIZED");
        List<Integer> ids = exam.getQuestionIds();
        require(ids != null && !ids.isEmpty() && ids.size() == new HashSet<>(ids).size()
                && Integer.valueOf(ids.size()).equals(exam.getTotalQuestions()) && answers != null
                && answers.size() == ids.size(), "EXAM_QUESTION_SET_MISMATCH");

        Map<Integer, ExamAnswer> byQuestion = new HashMap<>();
        for (ExamAnswer answer : answers) {
            require(answer != null && answer.getQuestionId() != null
                    && byQuestion.putIfAbsent(answer.getQuestionId(), answer) == null, "DUPLICATE_EXAM_ITEM");
        }

        String resultKey = "theory-exam:" + exam.getId();
        UUID eventId = UUID.nameUUIDFromBytes(("dts-practice:learning:" + resultKey).getBytes(StandardCharsets.UTF_8));
        String completedAt = exam.getCompletedAt().plusNanos(500).truncatedTo(ChronoUnit.MICROS).toString();
        List<Map<String, Object>> items = new ArrayList<>();
        List<Map<String, Object>> keys = new ArrayList<>();
        for (Integer id : ids) {
            ExamAnswer answer = byQuestion.get(id);
            require(answer != null, "EXAM_ITEM_MISSING");
            Map<String, Object> item = item(json, exam, answer, resultKey, completedAt);
            items.add(item);
            keys.add(Map.of("sourceOutcomeKey", item.get("sourceOutcomeKey"), "sourceRevision", 1,
                    "itemHash", LearningEventCodec.sha256(item)));
        }
        Map<String, Object> manifest = Map.of(
                "expectedCount", items.size(), "items", keys,
                "checksum", LearningEventCodec.sha256(Map.of("expectedCount", items.size(), "items", keys)));
        Map<String, Object> payload = Map.ofEntries(
                Map.entry("eventId", eventId.toString()), Map.entry("schemaVersion", 2),
                Map.entry("eventType", "RESULT_FINALIZED"), Map.entry("sourceService", "dts-practice"),
                Map.entry("occurredAt", completedAt), Map.entry("userId", exam.getUserId().toString()),
                Map.entry("licenseClass", exam.getExamType()), Map.entry("domain", "THEORY"),
                Map.entry("bankVersion", exam.getBankVersion()), Map.entry("resultKey", resultKey),
                Map.entry("sourceType", "THEORY_EXAM"), Map.entry("sourceSessionId", exam.getId().toString()),
                Map.entry("operation", "FINALIZE"), Map.entry("items", items), Map.entry("manifest", manifest));
        if ("ADAPTIVE".equals(exam.getMode())) {
            String timezone=exam.getAdaptiveLearningTimezone();
            require(timezone!=null && java.time.ZoneId.getAvailableZoneIds().contains(timezone),
                    "ADAPTIVE_TIMEZONE_UNVERIFIED");
            var adaptivePayload=new java.util.TreeMap<>(payload);
            adaptivePayload.put("learningTimezone",timezone);
            payload=Map.copyOf(adaptivePayload);
        }
        return new TheoryExamLearningEvent(eventId, resultKey, payload);
    }

    private static Map<String, Object> item(ObjectMapper json, Exam exam, ExamAnswer answer,
                                            String resultKey, String completedAt) {
        JsonNode snapshot;
        try {
            require(answer.getQuestionSnapshot() != null, "MISSING_QUESTION_SNAPSHOT");
            snapshot = json.readTree(answer.getQuestionSnapshot());
        } catch (JsonProcessingException error) {
            throw new Unverified("INVALID_QUESTION_SNAPSHOT");
        }
        require(snapshot != null && snapshot.isObject(), "INVALID_QUESTION_SNAPSHOT");
        var content = proof(json,snapshot,answer.getQuestionId(),exam.getBankVersion(),exam.getExamType());

        boolean unanswered = answer.getSelectedAnswer() == null || answer.getSelectedAnswer().isBlank();
        require(unanswered ? !Boolean.TRUE.equals(answer.getIsCorrect()) : answer.getIsCorrect() != null,
                "UNVERIFIED_EXAM_OUTCOME");
        String outcome = unanswered ? "UNANSWERED" : (answer.getIsCorrect() ? "CORRECT" : "INCORRECT");
        return Map.ofEntries(Map.entry("sourceOutcomeKey", resultKey + ":question:" + answer.getQuestionId()),
                Map.entry("sourceRevision", 1), Map.entry("operation", "UPSERT"),
                Map.entry("finalizedAt", completedAt), Map.entry("contentBuilderQuestionId", content.contentId().toString()),
                Map.entry("practiceQuestionId", answer.getQuestionId()), Map.entry("sourceQuestionId", content.sourceNumber()),
                Map.entry("contentVersion", Integer.toString(content.contentVersion())),
                Map.entry("sourceContentHash", content.sourceHash()),
                Map.entry("sourceContentHashSchema", CONTENT_HASH_SCHEMA), Map.entry("outcome", outcome),
                Map.entry("independence", "UNKNOWN"));
    }

    static ContentProof proof(ObjectMapper json, JsonNode snapshot, int practiceId, String bank, String license) {
        require(snapshot != null && snapshot.isObject(), "INVALID_QUESTION_SNAPSHOT");
        JsonNode identity = snapshot.path("learningIdentity");
        int sourceNumber = positiveInt(snapshot, "sourceQuestionId");
        require(positiveInt(snapshot, "id") == practiceId
                && bank.equals(snapshot.path("bankVersion").asText()), "SNAPSHOT_IDENTITY_MISMATCH");
        String uuid = identity.path("contentBuilderQuestionId").asText();
        try {
            require(UUID.fromString(uuid).toString().equals(uuid) && !new UUID(0,0).toString().equals(uuid),
                    "UNVERIFIED_CONTENT_BUILDER_ID");
        } catch (IllegalArgumentException error) {
            throw new Unverified("UNVERIFIED_CONTENT_BUILDER_ID");
        }
        JsonNode applicable = identity.path("applicableLicenses");
        JsonNode critical = identity.path("criticalLicenses");
        require(applicable.isArray() && critical.isArray(), "UNVERIFIED_LICENSES");
        Set<String> applicableSet = licenses(applicable);
        Set<String> criticalSet = licenses(critical);
        require(applicableSet.contains(license) && applicableSet.containsAll(criticalSet),
                "UNVERIFIED_LICENSES");
        int contentVersion = positiveInt(identity, "questionVersion");
        JsonNode options = snapshot.path("options");
        require(options.isArray() && !options.isEmpty()
                && snapshot.path("questionText").isTextual() && snapshot.path("correctAnswer").isTextual(),
                "UNVERIFIED_QUESTION_CONTENT");

        Map<String, Object> content = new java.util.TreeMap<>();
        content.put("schema", CONTENT_HASH_SCHEMA);
        content.put("contentBuilderQuestionId", uuid);
        content.put("practiceQuestionId", practiceId);
        content.put("sourceQuestionId", sourceNumber);
        content.put("bankVersion", bank);
        content.put("questionVersion", contentVersion);
        content.put("questionText", snapshot.get("questionText").textValue());
        content.put("options", json.convertValue(options, List.class));
        content.put("correctAnswer", snapshot.get("correctAnswer").textValue());
        content.put("applicableLicenses", applicableSet.stream().sorted().toList());
        content.put("criticalLicenses", criticalSet.stream().sorted().toList());
        content.put("mediaFileId", snapshot.path("mediaFileId").isTextual()
                ? snapshot.get("mediaFileId").textValue() : null);

        return new ContentProof(UUID.fromString(uuid),practiceId,sourceNumber,contentVersion,LearningEventCodec.sha256(content));
    }

    record ContentProof(UUID contentId,int practiceId,int sourceNumber,int contentVersion,String sourceHash) {}

    private static Set<String> licenses(JsonNode array) {
        Set<String> values = new HashSet<>();
        StreamSupport.stream(array.spliterator(), false).forEach(node -> {
            require(node.isTextual() && LICENSES.contains(node.textValue()), "UNVERIFIED_LICENSES");
            values.add(node.textValue());
        });
        return values;
    }

    private static int positiveInt(JsonNode node, String field) {
        JsonNode value = node.path(field);
        require(value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0, "INVALID_" + field);
        return value.intValue();
    }

    private static void require(boolean valid, String code) {
        if (!valid) throw new Unverified(code);
    }

    static final class Unverified extends IllegalArgumentException {
        Unverified(String code) { super(code); }
    }
}
