package com.dts.practice.service;

import com.dts.practice.exception.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Shared JSONB serialization helpers for single-table Critical and Wrong Review sessions.
 */
final class ReviewSessionJsonSupport {

    private static final TypeReference<List<Integer>> INT_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, StoredAnswerJson>> ANSWER_MAP_TYPE = new TypeReference<>() {};

    private ReviewSessionJsonSupport() {}

    static List<Integer> parseIdList(ObjectMapper mapper, String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Integer> ids = mapper.readValue(json, INT_LIST_TYPE);
            return ids == null ? List.of() : List.copyOf(ids);
        } catch (JsonProcessingException error) {
            throw BusinessException.conflict("Session question snapshot JSON is invalid");
        }
    }

    static Set<Integer> parseIdSet(ObjectMapper mapper, String json) {
        return new LinkedHashSet<>(parseIdList(mapper, json));
    }

    static Map<Integer, StoredAnswer> parseAnswers(ObjectMapper mapper, String json) {
        Map<Integer, StoredAnswer> result = new LinkedHashMap<>();
        if (json == null || json.isBlank()) {
            return result;
        }
        try {
            Map<String, StoredAnswerJson> raw = mapper.readValue(json, ANSWER_MAP_TYPE);
            if (raw == null) {
                return result;
            }
            for (Map.Entry<String, StoredAnswerJson> entry : raw.entrySet()) {
                StoredAnswerJson val = entry.getValue();
                if (val == null) {
                    continue;
                }
                result.put(
                        Integer.parseInt(entry.getKey()),
                        new StoredAnswer(
                                val.selectedAnswer(),
                                Boolean.TRUE.equals(val.isCorrect()),
                                parseTimestamp(val.answeredAt())
                        )
                );
            }
            return result;
        } catch (JsonProcessingException | NumberFormatException error) {
            throw BusinessException.conflict("Session answers JSON is invalid");
        }
    }

    static String writeAnswers(ObjectMapper mapper, Map<Integer, StoredAnswer> answers) {
        Map<String, StoredAnswerJson> raw = new LinkedHashMap<>();
        for (Map.Entry<Integer, StoredAnswer> entry : answers.entrySet()) {
            StoredAnswer val = entry.getValue();
            raw.put(
                    String.valueOf(entry.getKey()),
                    new StoredAnswerJson(
                            val.selectedAnswer(),
                            val.isCorrect(),
                            val.answeredAt().toString()
                    )
            );
        }
        return writeJson(mapper, raw);
    }

    static String writeJson(ObjectMapper mapper, Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw BusinessException.conflict("Could not serialize session JSON state");
        }
    }

    private static Instant parseTimestamp(String value) {
        if (value == null || value.isBlank()) {
            return Instant.EPOCH;
        }
        return OffsetDateTime.parse(value).toInstant();
    }

    record StoredAnswer(String selectedAnswer, boolean isCorrect, Instant answeredAt) {}

    private record StoredAnswerJson(String selectedAnswer, Boolean isCorrect, String answeredAt) {}
}
