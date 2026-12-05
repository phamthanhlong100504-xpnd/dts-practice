package com.dts.practice.service;

import com.dts.practice.entity.ExamAnswer;
import com.dts.practice.entity.Question;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Encodes and reads immutable per-answer question snapshots so historical exam reviews
 * remain unchanged when questions are updated or deactivated in Content Builder.
 */
public final class QuestionSnapshotHelper {

    private static final ObjectMapper FALLBACK_MAPPER = new ObjectMapper();

    private QuestionSnapshotHelper() {
    }

    public static String encode(ObjectMapper mapper, Question question) {
        if (question == null) {
            return null;
        }
        ObjectMapper om = mapper != null ? mapper : FALLBACK_MAPPER;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", question.getId());
        payload.put("sourceQuestionId", question.getSourceQuestionId());
        payload.put("chapter", question.getChapter());
        payload.put("questionText", question.getQuestionText());
        payload.put("options", readOptionsNode(om, question.getOptions()));
        payload.put("correctAnswer", question.getCorrectAnswer());
        payload.put("isCritical", question.getIsCritical());
        payload.put("explanation", question.getExplanation());
        payload.put("imageUrl", question.getImageUrl());
        payload.put("mediaFileId", question.getMediaFileId());
        payload.put("bankVersion", question.getBankVersion());
        // Pin learning identity alongside the original exam question.
        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("contentBuilderQuestionId", question.getContentBuilderQuestionId());
        identity.put("questionVersion", question.getQuestionVersion());
        identity.put("applicableLicenses", question.getApplicableLicenses());
        identity.put("criticalLicenses", question.getCriticalLicenses());
        payload.put("learningIdentity", identity);
        try {
            return om.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            return null;
        }
    }

    public static Question resolve(ObjectMapper mapper, ExamAnswer answer, Question liveQuestion) {
        if (answer == null || answer.getQuestionSnapshot() == null || answer.getQuestionSnapshot().isBlank()) {
            return liveQuestion;
        }
        ObjectMapper om = mapper != null ? mapper : FALLBACK_MAPPER;
        try {
            JsonNode node = om.readTree(answer.getQuestionSnapshot());
            if (node == null || !node.isObject() || !node.hasNonNull("questionText")) {
                return liveQuestion;
            }
            String optionsJson;
            JsonNode optsNode = node.get("options");
            if (optsNode == null || optsNode.isNull()) {
                optionsJson = liveQuestion != null ? liveQuestion.getOptions() : "[]";
            } else if (optsNode.isTextual()) {
                optionsJson = optsNode.asText();
            } else {
                optionsJson = om.writeValueAsString(optsNode);
            }

            UUID mediaId = null;
            if (node.hasNonNull("mediaFileId")) {
                mediaId = UUID.fromString(node.get("mediaFileId").asText());
            } else if (liveQuestion != null) {
                mediaId = liveQuestion.getMediaFileId();
            }

            return Question.builder()
                    .id(node.hasNonNull("id") ? node.get("id").asInt() : answer.getQuestionId())
                    .sourceQuestionId(node.hasNonNull("sourceQuestionId")
                            ? node.get("sourceQuestionId").asInt()
                            : (liveQuestion != null ? liveQuestion.getSourceQuestionId() : null))
                    .chapter(node.hasNonNull("chapter")
                            ? node.get("chapter").asInt()
                            : (liveQuestion != null ? liveQuestion.getChapter() : 1))
                    .questionText(node.get("questionText").asText())
                    .options(optionsJson)
                    .correctAnswer(node.hasNonNull("correctAnswer")
                            ? node.get("correctAnswer").asText()
                            : (liveQuestion != null ? liveQuestion.getCorrectAnswer() : null))
                    .isCritical(node.hasNonNull("isCritical")
                            ? node.get("isCritical").asBoolean()
                            : (liveQuestion != null ? liveQuestion.getIsCritical() : Boolean.FALSE))
                    .explanation(node.has("explanation") && !node.get("explanation").isNull()
                            ? node.get("explanation").asText()
                            : null)
                    .imageUrl(node.has("imageUrl") && !node.get("imageUrl").isNull()
                            ? node.get("imageUrl").asText()
                            : null)
                    .mediaFileId(mediaId)
                    .bankVersion(node.hasNonNull("bankVersion")
                            ? node.get("bankVersion").asText()
                            : (liveQuestion != null ? liveQuestion.getBankVersion() : null))
                    .isActive(liveQuestion != null ? liveQuestion.getIsActive() : Boolean.TRUE)
                    .build();
        } catch (Exception ex) {
            return liveQuestion;
        }
    }

    private static Object readOptionsNode(ObjectMapper om, String rawOptions) {
        if (rawOptions == null) {
            return null;
        }
        try {
            return om.readTree(rawOptions);
        } catch (JsonProcessingException ex) {
            return rawOptions;
        }
    }
}
