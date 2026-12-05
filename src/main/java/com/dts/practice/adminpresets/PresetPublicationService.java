package com.dts.practice.adminpresets;

import com.dts.practice.entity.PresetExamSet;
import com.dts.practice.entity.PresetExamSetQuestion;
import com.dts.practice.enums.PresetExamSetStatus;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.service.CurrentQuestionBank;
import com.dts.practice.service.PresetExamSetValidator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Publishes, archives, and resolves affected preset versions directly on preset_exam_sets (0 new tables, 0 audit tables).
 */
@Service
public class PresetPublicationService {

    private final JdbcTemplate jdbc;
    private final PresetExamSetValidator validator;

    public PresetPublicationService(JdbcTemplate jdbc, PresetExamSetValidator validator) {
        this.jdbc = jdbc;
        this.validator = validator;
    }

    public record Review(UUID draftId, String state, long revision, String fingerprint,
                         UUID submittedBy, UUID approvedBy, UUID publishedVersionId, String rejectionReason) {}

    public record Receipt(UUID logicalSetId, UUID versionId, String state,
                          String snapshotSha256, Instant at) {}

    public record Version(UUID id, UUID logicalSetId, int versionNumber, String code,
                          String bankVersion, String status, boolean active, boolean hasMissingQuestions) {
        public Version(UUID id, UUID logicalSetId, int versionNumber, String code,
                       String bankVersion, String status, boolean active) {
            this(id, logicalSetId, versionNumber, code, bankVersion, status, active, false);
        }
    }

    public record AffectedQuestionDetail(
            int order,
            int oldQuestionId,
            int oldSourceQuestionId,
            String oldQuestionText,
            int chapter,
            String resolutionType, // "REPLACED" | "DELETED"
            Integer suggestedQuestionId,
            Integer suggestedSourceQuestionId,
            String suggestedQuestionText
    ) {}

    public record AffectedPresetSummary(
            UUID presetId,
            UUID logicalSetId,
            int versionNumber,
            String code,
            String title,
            String licenseClass,
            String status,
            int totalQuestions,
            int missingCount,
            List<AffectedQuestionDetail> missingQuestions
    ) {}

    public record ResolvePresetRequest(
            String action, // "REPLACE_AND_PUBLISH" | "CLONE_DRAFT_TO_EDIT" | "ARCHIVE_ONLY"
            Map<Integer, Integer> replacements,
            Boolean useSuggestedReplacements,
            Boolean archiveSourceImmediately
    ) {}

    @Transactional
    public Receipt publish(UUID id, UUID actor) {
        PresetRow row = lockPreset(id);
        if (row.status() == PresetExamSetStatus.PUBLISHED) {
            return new Receipt(row.logicalSetId(), row.id(), "ACTIVE", null, Instant.now());
        }
        if (row.status() != PresetExamSetStatus.DRAFT) {
            throw BusinessException.conflict("Chỉ có thể công bố bộ đề từ trạng thái Bản nháp (DRAFT).");
        }
        if (row.bankVersion() == null || "legacy-v1".equalsIgnoreCase(row.bankVersion())) {
            throw BusinessException.conflict("Ngân hàng câu hỏi của bộ đề không còn hợp lệ.");
        }

        validatePresetEntries(row);

        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?::text, 0))", rs -> {}, row.logicalSetId().toString());

        jdbc.update(
                "UPDATE preset_exam_sets SET status = 'ARCHIVED', is_active = FALSE, has_missing_questions = FALSE, updated_at = NOW() "
                        + "WHERE logical_set_id = ? AND id <> ? AND (status = 'PUBLISHED' OR is_active = TRUE)",
                row.logicalSetId(), row.id()
        );
        jdbc.update(
                "UPDATE preset_exam_sets SET status = 'PUBLISHED', is_active = TRUE, has_missing_questions = FALSE, updated_at = NOW() "
                        + "WHERE id = ?",
                row.id()
        );

        return new Receipt(row.logicalSetId(), row.id(), "ACTIVE", null, Instant.now());
    }

    @Transactional
    public Receipt archive(UUID versionId, UUID actor) {
        PresetRow row = lockPreset(versionId);
        if (row.status() == PresetExamSetStatus.ARCHIVED && !row.isActive() && !row.hasMissingQuestions()) {
            return new Receipt(row.logicalSetId(), versionId, "ARCHIVED", null, Instant.now());
        }
        jdbc.update(
                "UPDATE preset_exam_sets SET status = 'ARCHIVED', is_active = FALSE, has_missing_questions = FALSE, updated_at = NOW() WHERE id = ?",
                versionId
        );
        return new Receipt(row.logicalSetId(), versionId, "ARCHIVED", null, Instant.now());
    }

    @Transactional(readOnly = true)
    public List<Version> versions(UUID logicalSetId) {
        return jdbc.query(
                "SELECT id, logical_set_id, version_number, code, bank_version, status, is_active, "
                        + "CASE WHEN status = 'ARCHIVED' THEN FALSE ELSE has_missing_questions END AS effective_missing "
                        + "FROM preset_exam_sets WHERE logical_set_id = ? ORDER BY version_number ASC",
                (r, i) -> new Version(
                        (UUID) r.getObject("id"),
                        (UUID) r.getObject("logical_set_id"),
                        r.getInt("version_number"),
                        r.getString("code"),
                        r.getString("bank_version"),
                        r.getString("status"),
                        r.getBoolean("is_active"),
                        r.getBoolean("effective_missing")
                ),
                logicalSetId
        );
    }

    @Transactional(readOnly = true)
    public List<AffectedPresetSummary> listAffectedPresets() {
        List<PresetRow> presets = jdbc.query(
                "SELECT id, logical_set_id, source_version_id, version_number, code, title, license_class, "
                        + "bank_version, total_questions, duration_minutes, display_order, status, is_active, has_missing_questions "
                        + "FROM preset_exam_sets WHERE has_missing_questions = TRUE AND status IN ('PUBLISHED', 'DRAFT') "
                        + "ORDER BY CASE WHEN status = 'PUBLISHED' THEN 0 ELSE 1 END, updated_at DESC",
                PRESET_MAPPER
        );

        List<AffectedPresetSummary> result = new ArrayList<>();
        Map<Integer, Optional<ReplacementInfo>> replacements = new HashMap<>();
        Map<ReplacementEligibility, Boolean> eligibility = new HashMap<>();
        for (PresetRow preset : presets) {
            List<AffectedQuestionDetail> missing = jdbc.query(
                    "SELECT pq.question_order, q.id, q.source_question_id, q.question_text, q.chapter, q.replaced_by_question_id "
                            + "FROM preset_exam_set_questions pq "
                            + "JOIN questions q ON q.id = pq.question_id "
                            + "WHERE pq.preset_exam_set_id = ? AND q.is_active = FALSE "
                            + "ORDER BY pq.question_order ASC",
                    (rs, idx) -> {
                        Integer direct = (Integer) rs.getObject("replaced_by_question_id");
                        ReplacementInfo tip = direct == null ? null : replacements.computeIfAbsent(direct,
                                questionId -> Optional.ofNullable(resolveLatestActiveQuestion(questionId))).orElse(null);
                        if (tip != null && !eligibility.computeIfAbsent(new ReplacementEligibility(tip.questionId(), preset.licenseClass()),
                                key -> eligibleReplacement(key.questionId(), key.licenseClass()))) {
                            tip = null;
                        }
                        return new AffectedQuestionDetail(
                                rs.getInt("question_order"),
                                rs.getInt("id"),
                                rs.getInt("source_question_id"),
                                rs.getString("question_text"),
                                rs.getInt("chapter"),
                                tip != null ? "REPLACED" : "DELETED",
                                tip == null ? null : tip.questionId(),
                                tip == null ? null : tip.sourceQuestionId(),
                                tip == null ? null : tip.questionText()
                        );
                    },
                    preset.id()
            );
            if (!missing.isEmpty()) {
                result.add(new AffectedPresetSummary(
                        preset.id(),
                        preset.logicalSetId(),
                        preset.versionNumber(),
                        preset.code(),
                        preset.title(),
                        preset.licenseClass(),
                        preset.status().name(),
                        preset.totalQuestions(),
                        missing.size(),
                        missing
                ));
            }
        }
        return result;
    }

    @Transactional
    public Receipt resolveAffectedPreset(UUID presetId, ResolvePresetRequest request, UUID actor) {
        if (request == null || request.action() == null || request.action().isBlank()) {
            throw BusinessException.badRequest("Cần chọn hướng xử lý bộ đề.");
        }
        PresetRow source = lockPreset(presetId);
        String action = request.action().trim().toUpperCase(java.util.Locale.ROOT);

        if ("ARCHIVE_ONLY".equals(action)) {
            return archive(presetId, actor);
        }
        if ("REPLACE_AND_PUBLISH".equals(action) && source.status() == PresetExamSetStatus.ARCHIVED) {
            throw BusinessException.conflict("Phiên bản này đã lưu trữ. Hãy tải lại bộ đề hiện hành.");
        }
        return resolveAffectedQuestions(source, action, request, actor, false);
    }

    /** Recheck immediately after taking the same row lock as the individual action. */
    @Transactional
    public Optional<Receipt> replaceQueuedPreset(UUID presetId, UUID actor) {
        var candidate = findLockedPreset(presetId);
        if (candidate.isEmpty() || candidate.get().status() != PresetExamSetStatus.PUBLISHED
                || !candidate.get().hasMissingQuestions()) {
            return Optional.empty();
        }
        var request = new ResolvePresetRequest("REPLACE_AND_PUBLISH", Map.of(), true, false);
        return Optional.ofNullable(resolveAffectedQuestions(candidate.get(), request.action(), request, actor, true));
    }

    private Receipt resolveAffectedQuestions(PresetRow source, String action, ResolvePresetRequest request,
                                             UUID actor, boolean requireAffected) {
        List<Map<String, Object>> currentEntries = jdbc.queryForList(
                "SELECT pq.question_order, q.id, q.is_active, q.replaced_by_question_id "
                        + "FROM preset_exam_set_questions pq JOIN questions q ON q.id = pq.question_id "
                        + "WHERE pq.preset_exam_set_id = ? ORDER BY pq.question_order ASC",
                source.id()
        );
        if (currentEntries.isEmpty()) {
            throw BusinessException.conflict("Bộ đề không có câu hỏi nào.");
        }
        if (requireAffected && currentEntries.stream().allMatch(entry -> Boolean.TRUE.equals(entry.get("is_active")))) {
            return null;
        }

        boolean useSuggested = !Boolean.FALSE.equals(request.useSuggestedReplacements());
        Map<Integer, Integer> explicit = request.replacements() == null ? Map.of() : request.replacements();

        List<Integer> nextQuestionIds = new ArrayList<>();
        Set<Integer> seen = new LinkedHashSet<>();
        int missingWithoutReplacement = 0;

        for (Map<String, Object> entry : currentEntries) {
            int qId = ((Number) entry.get("id")).intValue();
            boolean active = Boolean.TRUE.equals(entry.get("is_active"));
            if (active) {
                if (seen.add(qId)) {
                    nextQuestionIds.add(qId);
                }
                continue;
            }

            Integer replacementId = explicit.get(qId);
            if (replacementId == null && useSuggested) {
                Object rawDirect = entry.get("replaced_by_question_id");
                if (rawDirect instanceof Number n) {
                    ReplacementInfo tip = resolveLatestActiveQuestion(n.intValue());
                    if (tip != null) {
                        replacementId = tip.questionId();
                    }
                }
            }

            if (replacementId == null) {
                missingWithoutReplacement++;
                continue;
            }
            verifyEligibleReplacement(replacementId, source.licenseClass());
            if (!seen.add(replacementId)) {
                throw BusinessException.badRequest("Câu hỏi thay thế #" + replacementId + " bị trùng lặp với câu đã có trong đề.");
            }
            nextQuestionIds.add(replacementId);
        }

        if ("REPLACE_AND_PUBLISH".equals(action)) {
            if (missingWithoutReplacement > 0) {
                throw BusinessException.badRequest(
                        "Vẫn còn " + missingWithoutReplacement + " câu hỏi bị xóa chưa được chọn câu thay thế. "
                                + "Vui lòng bổ sung câu hỏi thay thế trước khi công bố."
                );
            }
            if (nextQuestionIds.isEmpty()) {
                throw BusinessException.badRequest("Bộ đề sau thay thế không thể rỗng.");
            }
            return createNextVersionAndOptionallyPublish(source, nextQuestionIds, true);
        }

        if ("CLONE_DRAFT_TO_EDIT".equals(action)) {
            if (Boolean.TRUE.equals(request.archiveSourceImmediately()) && source.status() == PresetExamSetStatus.PUBLISHED) {
                archive(source.id(), actor);
            }
            if (source.status() == PresetExamSetStatus.DRAFT) {
                if (nextQuestionIds.isEmpty()) {
                    throw BusinessException.badRequest("Cần giữ ít nhất 1 câu hợp lệ trong bản nháp.");
                }
                jdbc.update("DELETE FROM preset_exam_set_questions WHERE preset_exam_set_id = ?", source.id());
                for (int i = 0; i < nextQuestionIds.size(); i++) {
                    jdbc.update(
                            "INSERT INTO preset_exam_set_questions(preset_exam_set_id, question_order, question_id) VALUES (?, ?, ?)",
                            source.id(), i + 1, nextQuestionIds.get(i)
                    );
                }
                jdbc.update(
                        "UPDATE preset_exam_sets SET total_questions = ?, has_missing_questions = FALSE, updated_at = NOW() WHERE id = ?",
                        nextQuestionIds.size(), source.id()
                );
                return new Receipt(source.logicalSetId(), source.id(), "DRAFT", null, Instant.now());
            }
            return createNextVersionAndOptionallyPublish(source, nextQuestionIds, false);
        }

        throw BusinessException.badRequest("Hướng xử lý không hợp lệ: " + request.action());
    }

    /** Legacy compatibility stubs for endpoints without 5-table review state. */
    @Transactional(readOnly = true)
    public Review review(UUID id) {
        PresetRow row = lockPreset(id);
        return new Review(row.id(), row.status().name(), 1L, null, null, null,
                row.status() == PresetExamSetStatus.PUBLISHED ? row.id() : null, null);
    }

    @Transactional
    public Review submit(UUID id, long expectedRevision, UUID actor) {
        PresetRow row = lockPreset(id);
        validatePresetEntries(row);
        return new Review(row.id(), "IN_REVIEW", expectedRevision, null, actor, null, null, null);
    }

    @Transactional
    public Review approve(UUID id, UUID actor) {
        PresetRow row = lockPreset(id);
        return new Review(row.id(), "APPROVED", 1L, null, null, actor, null, null);
    }

    @Transactional
    public Review reject(UUID id, UUID actor, String reason) {
        PresetRow row = lockPreset(id);
        return new Review(row.id(), "REJECTED", 1L, null, null, actor, null, reason);
    }

    private Receipt createNextVersionAndOptionallyPublish(PresetRow source, List<Integer> questionIds, boolean publishNow) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?::text, 0))", rs -> {}, source.logicalSetId().toString());
        Integer maxVer = jdbc.queryForObject(
                "SELECT COALESCE(MAX(version_number), 0) FROM preset_exam_sets WHERE logical_set_id = ?",
                Integer.class, source.logicalSetId()
        );
        int nextVer = (maxVer == null ? source.versionNumber() : maxVer) + 1;
        UUID newId = UUID.randomUUID();
        int totalQ = Math.max(1, questionIds.size());

        jdbc.update(
                "INSERT INTO preset_exam_sets(id, logical_set_id, source_version_id, version_number, code, title, "
                        + "license_class, bank_version, total_questions, duration_minutes, display_order, status, is_active, has_missing_questions) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', FALSE, FALSE)",
                newId, source.logicalSetId(), source.id(), nextVer, source.code(), source.title(),
                source.licenseClass(), source.bankVersion(), totalQ, source.durationMinutes(), source.displayOrder()
        );

        for (int i = 0; i < questionIds.size(); i++) {
            jdbc.update(
                    "INSERT INTO preset_exam_set_questions(preset_exam_set_id, question_order, question_id) VALUES (?, ?, ?)",
                    newId, i + 1, questionIds.get(i)
            );
        }

        if (publishNow) {
            validatePresetEntries(new PresetRow(
                    newId, source.logicalSetId(), source.id(), nextVer, source.code(), source.title(),
                    source.licenseClass(), source.bankVersion(), totalQ, source.durationMinutes(),
                    source.displayOrder(), PresetExamSetStatus.DRAFT, false, false
            ));
            jdbc.update(
                    "UPDATE preset_exam_sets SET status = 'ARCHIVED', is_active = FALSE, has_missing_questions = FALSE, updated_at = NOW() "
                            + "WHERE logical_set_id = ? AND id <> ? AND (status = 'PUBLISHED' OR is_active = TRUE)",
                    source.logicalSetId(), newId
            );
            jdbc.update(
                    "UPDATE preset_exam_sets SET status = 'PUBLISHED', is_active = TRUE, has_missing_questions = FALSE, updated_at = NOW() "
                            + "WHERE id = ?",
                    newId
            );
            return new Receipt(source.logicalSetId(), newId, "ACTIVE", null, Instant.now());
        }
        return new Receipt(source.logicalSetId(), newId, "DRAFT", null, Instant.now());
    }

    private void verifyEligibleReplacement(int questionId, String licenseClass) {
        if (!eligibleReplacement(questionId, licenseClass)) {
            throw BusinessException.conflict("Câu hỏi thay thế #" + questionId + " không hoạt động hoặc không thuộc hạng " + licenseClass);
        }
    }

    private boolean eligibleReplacement(int questionId, String licenseClass) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1 FROM questions WHERE id = ? AND bank_version <> 'legacy-v1' AND is_active = TRUE
                        AND deleted_at IS NULL AND jsonb_exists(applicable_licenses, ?)
                )
                """, Boolean.class, questionId, licenseClass));
    }

    private ReplacementInfo resolveLatestActiveQuestion(Integer startId) {
        Integer cursor = startId;
        int guard = 0;
        Set<Integer> visited = new HashSet<>();
        while (cursor != null && visited.add(cursor) && guard++ < 20) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id, source_question_id, question_text, is_active, replaced_by_question_id FROM questions WHERE id = ?",
                    cursor
            );
            if (rows.isEmpty()) {
                return null;
            }
            Map<String, Object> row = rows.getFirst();
            if (Boolean.TRUE.equals(row.get("is_active"))) {
                return new ReplacementInfo(
                        ((Number) row.get("id")).intValue(),
                        ((Number) row.get("source_question_id")).intValue(),
                        (String) row.get("question_text")
                );
            }
            Object next = row.get("replaced_by_question_id");
            cursor = next instanceof Number n ? n.intValue() : null;
        }
        return null;
    }

    private void validatePresetEntries(PresetRow row) {
        PresetExamSet set = PresetExamSet.builder()
                .id(row.id())
                .code(row.code())
                .licenseClass(row.licenseClass())
                .bankVersion(row.bankVersion())
                .totalQuestions(row.totalQuestions())
                .durationMinutes(row.durationMinutes())
                .status(PresetExamSetStatus.DRAFT)
                .build();
        List<PresetExamSetQuestion> entries = jdbc.query(
                "SELECT question_order, question_id FROM preset_exam_set_questions WHERE preset_exam_set_id = ? ORDER BY question_order",
                (r, i) -> PresetExamSetQuestion.builder()
                        .presetExamSetId(row.id())
                        .questionOrder(r.getInt(1))
                        .questionId(r.getInt(2))
                        .build(),
                row.id()
        );
        validator.validateDraft(set, entries);
    }

    private PresetRow lockPreset(UUID id) {
        return findLockedPreset(id).orElseThrow(() -> BusinessException.notFound("Preset exam set not found"));
    }

    private Optional<PresetRow> findLockedPreset(UUID id) {
        return jdbc.query(
                "SELECT id, logical_set_id, source_version_id, version_number, code, title, license_class, "
                        + "bank_version, total_questions, duration_minutes, display_order, status, is_active, has_missing_questions "
                        + "FROM preset_exam_sets WHERE id = ? FOR UPDATE",
                PRESET_MAPPER,
                id
        ).stream().findFirst();
    }

    private record ReplacementInfo(int questionId, int sourceQuestionId, String questionText) {}
    private record ReplacementEligibility(int questionId, String licenseClass) {}

    private record PresetRow(
            UUID id,
            UUID logicalSetId,
            UUID sourceVersionId,
            int versionNumber,
            String code,
            String title,
            String licenseClass,
            String bankVersion,
            int totalQuestions,
            int durationMinutes,
            int displayOrder,
            PresetExamSetStatus status,
            boolean isActive,
            boolean hasMissingQuestions
    ) {}

    private static final org.springframework.jdbc.core.RowMapper<PresetRow> PRESET_MAPPER = (rs, i) -> new PresetRow(
            (UUID) rs.getObject("id"),
            (UUID) rs.getObject("logical_set_id"),
            (UUID) rs.getObject("source_version_id"),
            rs.getInt("version_number"),
            rs.getString("code"),
            rs.getString("title"),
            rs.getString("license_class"),
            rs.getString("bank_version"),
            rs.getInt("total_questions"),
            rs.getInt("duration_minutes"),
            rs.getInt("display_order"),
            PresetExamSetStatus.valueOf(rs.getString("status")),
            rs.getBoolean("is_active"),
            rs.getBoolean("has_missing_questions")
    );
}
