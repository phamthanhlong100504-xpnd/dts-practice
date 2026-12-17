package com.dts.practice.service;

import com.dts.practice.dto.event.TheoryContentSyncEvent;
import com.dts.practice.entity.PresetExamSet;
import com.dts.practice.entity.Question;
import com.dts.practice.enums.PresetExamSetStatus;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.repository.PresetExamSetRepository;
import com.dts.practice.repository.QuestionRepository;
import com.dts.practice.service.ContentBuilderQuestionClient.RemoteBank;
import com.dts.practice.service.ContentBuilderQuestionClient.RemoteQuestion;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Synchronizes published theory questions from dts-content-builder into dts_practice.questions,
 * hard-deleting unreferenced removed questions, soft-deactivating history-referenced questions,
 * and surfacing mandatory replacement warnings when fixed presets or license quotas fall short.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ContentBuilderQuestionSyncService {

    private final ContentBuilderQuestionClient client;
    private final QuestionRepository questionRepository;
    private final PresetExamSetRepository presetExamSetRepository;
    private final PresetExamSetValidator presetExamSetValidator;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final CacheManager cacheManager;

    @Transactional
    public SyncReport syncCurrentBank() {
        String activeBank = CurrentQuestionBank.currentVersion();
        RemoteBank remote = client.fetchCatalog(activeBank);
        if (remote == null || remote.questions() == null) {
            throw BusinessException.conflict("Content Builder returned an empty question catalog payload");
        }

        List<Question> localRows = questionRepository.findByBankVersion(activeBank);
        Map<UUID, Question> byCbId = new HashMap<>();
        Map<Integer, Question> bySourceId = new HashMap<>();
        int maxSourceId = 600;
        for (Question q : localRows) {
            if (q.getContentBuilderQuestionId() != null) {
                byCbId.put(q.getContentBuilderQuestionId(), q);
            }
            if (q.getSourceQuestionId() != null) {
                bySourceId.put(q.getSourceQuestionId(), q);
                maxSourceId = Math.max(maxSourceId, q.getSourceQuestionId());
            }
        }

        Set<UUID> remoteCbIds = new HashSet<>();
        for (RemoteQuestion item : remote.questions()) {
            if (item.contentBuilderQuestionId() != null) {
                remoteCbIds.add(item.contentBuilderQuestionId());
            }
        }

        Set<UUID> seenCbIds = new HashSet<>();
        int inserted = 0;
        int updated = 0;

        for (RemoteQuestion item : remote.questions()) {
            if (item.contentBuilderQuestionId() == null) {
                continue;
            }
            seenCbIds.add(item.contentBuilderQuestionId());

            Question target = byCbId.get(item.contentBuilderQuestionId());
            if (target == null && item.sourceQuestionId() != null) {
                Question matchedBySource = bySourceId.get(item.sourceQuestionId());
                if (matchedBySource != null && (matchedBySource.getContentBuilderQuestionId() == null
                        || !remoteCbIds.contains(matchedBySource.getContentBuilderQuestionId()))) {
                    target = matchedBySource;
                }
            }

            String optionsJson = serializeOptions(item);
            if (target == null) {
                int assignedSourceId = item.sourceQuestionId() != null && !bySourceId.containsKey(item.sourceQuestionId())
                        ? item.sourceQuestionId()
                        : ++maxSourceId;
                Question created = Question.builder()
                        .chapter(item.chapter())
                        .questionText(item.questionText())
                        .options(optionsJson)
                        .correctAnswer(item.correctAnswer())
                        .isCritical(item.isCritical())
                        .explanation(item.explanation())
                        .bankVersion(activeBank)
                        .sourceQuestionId(assignedSourceId)
                        .applicableLicenses(item.applicableLicenses())
                        .criticalLicenses(item.criticalLicenses() != null ? item.criticalLicenses() : List.of())
                        .contentBuilderQuestionId(item.contentBuilderQuestionId())
                        .mediaFileId(item.mediaFileId())
                        .isActive(true)
                        .deletedAt(null)
                        .build();
                Question saved = questionRepository.save(created);
                byCbId.put(item.contentBuilderQuestionId(), saved);
                bySourceId.put(assignedSourceId, saved);
                inserted++;
            } else {
                boolean changed = applyUpdates(target, item, optionsJson);
                if (changed) {
                    questionRepository.save(target);
                    updated++;
                }
            }
        }

        int deleted = 0;
        int deactivated = 0;
        for (Question existing : localRows) {
            if (existing.getContentBuilderQuestionId() == null) {
                continue;
            }
            if (seenCbIds.contains(existing.getContentBuilderQuestionId())) {
                continue;
            }
            if (hasAnyReference(existing.getId())) {
                if (!Boolean.FALSE.equals(existing.getIsActive())) {
                    existing.setIsActive(false);
                    existing.setDeletedAt(Instant.now());
                    questionRepository.save(existing);
                    deactivated++;
                }
            } else {
                questionRepository.delete(existing);
                deleted++;
            }
        }

        questionRepository.flush();
        refreshPresetMissingFlags();
        evictCaches();

        WarningsReport warnings = buildWarningsReport();
        log.info("Synced bank {}: inserted={}, updated={}, deleted={}, deactivated={}, replacementRequired={}",
                activeBank, inserted, updated, deleted, deactivated, warnings.replacementRequired());

        return new SyncReport(
                activeBank,
                remote.questions().size(),
                inserted,
                updated,
                deleted,
                deactivated,
                warnings.replacementRequired(),
                warnings.affectedPresets(),
                warnings.quotaWarnings()
        );
    }

    @Transactional
    public void handleKafkaEvent(TheoryContentSyncEvent event) {
        if (event == null || event.eventType() == null) {
            return;
        }
        switch (event.eventType()) {
            case "CHAPTER_PUBLISHED", "CHAPTER_ARCHIVED" -> {
                if (event.chapterId() != null) {
                    int chapterNum = event.chapterNumber() != null && event.chapterNumber() >= 0
                            ? event.chapterNumber()
                            : 0;
                    jdbcTemplate.update(
                            "UPDATE questions SET chapter_title = ?, "
                                    + "chapter = CASE WHEN ? > 0 THEN ? ELSE chapter END, "
                                    + "updated_at = NOW() "
                                    + "WHERE content_builder_chapter_id = ?",
                            event.chapterTitle(),
                            chapterNum,
                            chapterNum,
                            event.chapterId()
                    );
                    if (chapterNum >= 1 && chapterNum <= 6 && event.chapterTitle() != null && !event.chapterTitle().isBlank()) {
                        String eventBank = event.bankVersion() != null && !event.bankVersion().isBlank()
                                ? event.bankVersion().trim()
                                : CurrentQuestionBank.currentVersion();
                        if (!"legacy-v1".equalsIgnoreCase(eventBank)
                                && "CHAPTER_PUBLISHED".equals(event.eventType())
                                && !Boolean.FALSE.equals(event.activateBank())) {
                            CurrentQuestionBank.setCurrentVersion(eventBank);
                        }
                        jdbcTemplate.update(
                                "UPDATE question_bank_chapters SET title = ? WHERE bank_version = ? AND chapter = ?",
                                event.chapterTitle().trim(),
                                eventBank,
                                chapterNum
                        );
                    }
                    evictCaches();
                }
            }
            case "QUESTION_PUBLISHED" -> handleQuestionPublished(event);
            case "QUESTION_ARCHIVED" -> handleQuestionArchived(event);
            case "BANK_ACTIVATED" -> handleBankActivated(event);
            case "BANK_DELETED" -> handleBankDeleted(event);
            default -> log.debug("Ignoring unknown Content Builder sync event type: {}", event.eventType());
        }
    }

    private void handleQuestionPublished(TheoryContentSyncEvent event) {
        if (event.contentBuilderQuestionId() == null || event.options() == null || event.options().size() < 2 || event.correctAnswer() == null) {
            return;
        }
        String optionsJson = serializeKafkaOptions(event);
        int chapterNumber = event.chapterNumber() != null && event.chapterNumber() >= 0 ? event.chapterNumber() : 0;
        int questionVersion = event.questionVersion() != null && event.questionVersion() > 0 ? event.questionVersion() : 1;
        String targetBank = event.bankVersion() != null && !event.bankVersion().isBlank()
                ? event.bankVersion().trim()
                : CurrentQuestionBank.currentVersion();
        if (event.bankVersion() != null && !event.bankVersion().isBlank()
                && !"legacy-v1".equalsIgnoreCase(targetBank)
                && !targetBank.equals(CurrentQuestionBank.currentVersion())
                && !Boolean.FALSE.equals(event.activateBank())) {
            CurrentQuestionBank.setCurrentVersion(targetBank);
        }

        Question existing = questionRepository.findByContentBuilderQuestionId(event.contentBuilderQuestionId()).orElse(null);
        Question previous = existing == null && event.previousQuestionId() != null
                ? questionRepository.findByContentBuilderQuestionId(event.previousQuestionId()).orElse(null)
                : null;
        if (existing == null && previous == null && event.sourceQuestionId() != null) {
            existing = questionRepository.findByBankVersionAndSourceQuestionId(targetBank, event.sourceQuestionId()).orElse(null);
        }

        if (previous != null && existing == null) {
            if (hasAnyReference(previous.getId())) {
                previous.setIsActive(false);
                previous.setDeletedAt(Instant.now());
                questionRepository.saveAndFlush(previous);

                Question created = buildQuestionFromEvent(event, optionsJson, chapterNumber, questionVersion, previous.getSourceQuestionId(), targetBank);
                Question savedV2 = questionRepository.saveAndFlush(created);

                previous.setReplacedByQuestionId(savedV2.getId());
                questionRepository.save(previous);
            } else {
                applyKafkaUpdates(previous, event, optionsJson, chapterNumber, questionVersion, targetBank);
                previous.setContentBuilderQuestionId(event.contentBuilderQuestionId());
                previous.setReplacedByQuestionId(null);
                questionRepository.save(previous);
            }
        } else if (existing != null) {
            applyKafkaUpdates(existing, event, optionsJson, chapterNumber, questionVersion, targetBank);
            existing.setContentBuilderQuestionId(event.contentBuilderQuestionId());
            existing.setReplacedByQuestionId(null);
            questionRepository.save(existing);
        } else {
            Integer maxSource = questionRepository.findMaxSourceQuestionId(targetBank);
            int nextSource = Math.max(maxSource == null ? 600 : maxSource, 600) + 1;
            int assignedSourceId = event.sourceQuestionId() != null
                    && questionRepository.findByBankVersionAndSourceQuestionId(targetBank, event.sourceQuestionId()).isEmpty()
                    ? event.sourceQuestionId()
                    : nextSource;
            Question created = buildQuestionFromEvent(event, optionsJson, chapterNumber, questionVersion, assignedSourceId, targetBank);
            questionRepository.save(created);
        }

        questionRepository.flush();
        refreshPresetMissingFlags();
        evictCaches();
    }

    private void handleQuestionArchived(TheoryContentSyncEvent event) {
        if (event.contentBuilderQuestionId() == null) {
            return;
        }
        Question existing = questionRepository.findByContentBuilderQuestionId(event.contentBuilderQuestionId()).orElse(null);
        if (existing == null) {
            return;
        }
        // If a newer replacement was already recorded via QUESTION_PUBLISHED, keep the replacement pointer
        if (existing.getReplacedByQuestionId() != null && Boolean.FALSE.equals(existing.getIsActive())) {
            refreshPresetMissingFlags();
            return;
        }
        if (hasAnyReference(existing.getId())) {
            if (!Boolean.FALSE.equals(existing.getIsActive())) {
                existing.setIsActive(false);
                existing.setDeletedAt(Instant.now());
                questionRepository.save(existing);
            }
        } else {
            questionRepository.delete(existing);
        }
        questionRepository.flush();
        refreshPresetMissingFlags();
        evictCaches();
    }

    private void handleBankActivated(TheoryContentSyncEvent event) {
        if (event.bankVersion() == null || event.bankVersion().isBlank()) {
            return;
        }
        String targetBank = event.bankVersion().trim();
        if ("legacy-v1".equalsIgnoreCase(targetBank)) {
            return;
        }
        jdbcTemplate.update(
                "UPDATE questions SET is_active = TRUE, deleted_at = NULL, updated_at = NOW() "
                        + "WHERE bank_version = ? AND replaced_by_question_id IS NULL",
                targetBank
        );
        CurrentQuestionBank.setCurrentVersion(targetBank);
        refreshPresetMissingFlags();
        evictCaches();
    }

    private void handleBankDeleted(TheoryContentSyncEvent event) {
        if (event.bankVersion() == null || event.bankVersion().isBlank()) {
            return;
        }
        String deletedBank = event.bankVersion().trim();
        if (CurrentQuestionBank.DEFAULT_VERSION.equalsIgnoreCase(deletedBank)
                || "legacy-v1".equalsIgnoreCase(deletedBank)) {
            return;
        }

        List<Question> bankQuestions = questionRepository.findByBankVersion(deletedBank);
        int deletedCount = 0;
        int deactivatedCount = 0;
        for (Question q : bankQuestions) {
            if (hasAnyReferenceForDeletion(q.getId())) {
                if (!Boolean.FALSE.equals(q.getIsActive())) {
                    q.setIsActive(false);
                    q.setDeletedAt(Instant.now());
                    questionRepository.save(q);
                    deactivatedCount++;
                }
            } else {
                questionRepository.delete(q);
                deletedCount++;
            }
        }
        questionRepository.flush();

        if (deactivatedCount == 0) {
            jdbcTemplate.update("DELETE FROM question_bank_chapters WHERE bank_version = ?", deletedBank);
        }

        if (deletedBank.equals(CurrentQuestionBank.currentVersion())) {
            String fallbackBank = resolveFallbackActiveBankVersion(deletedBank);
            CurrentQuestionBank.setCurrentVersion(fallbackBank);
        }
        refreshPresetMissingFlags();
        evictCaches();
        log.info("Processed BANK_DELETED for '{}': deleted={}, deactivated={}, currentBank='{}'",
                deletedBank, deletedCount, deactivatedCount, CurrentQuestionBank.currentVersion());
    }

    private String resolveFallbackActiveBankVersion(String excludedBank) {
        List<String> versions = jdbcTemplate.query(
                "SELECT bank_version FROM questions "
                        + "WHERE is_active = TRUE AND deleted_at IS NULL AND bank_version <> 'legacy-v1' AND bank_version <> ? "
                        + "GROUP BY bank_version "
                        + "ORDER BY CASE WHEN COUNT(*) >= 250 THEN 0 ELSE 1 END ASC, "
                        + "CASE WHEN bank_version = ? THEN 0 ELSE 1 END ASC, "
                        + "MAX(updated_at) DESC LIMIT 1",
                (rs, rowNum) -> rs.getString(1),
                excludedBank,
                CurrentQuestionBank.DEFAULT_VERSION
        );
        if (!versions.isEmpty() && versions.getFirst() != null && !versions.getFirst().isBlank()) {
            return versions.getFirst().trim();
        }
        return CurrentQuestionBank.DEFAULT_VERSION;
    }

    private boolean hasAnyReferenceForDeletion(Integer questionId) {
        if (hasAnyReference(questionId)) {
            return true;
        }
        Boolean extraRef = jdbcTemplate.queryForObject("""
                SELECT (
                    EXISTS(SELECT 1 FROM chapter_learning_progress WHERE question_id = ?)
                    OR EXISTS(SELECT 1 FROM chapter_last_question WHERE last_question_id = ?)
                    OR EXISTS(SELECT 1 FROM chapter_question_bookmarks WHERE question_id = ?)
                    OR EXISTS(SELECT 1 FROM critical_question_progress WHERE question_id = ?)
                    OR EXISTS(SELECT 1 FROM wrong_question_progress WHERE question_id = ?)
                    OR EXISTS(SELECT 1 FROM critical_question_session_items WHERE question_id = ?)
                    OR EXISTS(SELECT 1 FROM wrong_question_review_session_items WHERE question_id = ?)
                )
                """,
                Boolean.class,
                questionId, questionId, questionId, questionId, questionId, questionId, questionId
        );
        return Boolean.TRUE.equals(extraRef);
    }

    private Question buildQuestionFromEvent(
            TheoryContentSyncEvent event,
            String optionsJson,
            int chapterNumber,
            int questionVersion,
            int sourceQuestionId,
            String bankVersion
    ) {
        return Question.builder()
                .chapter(chapterNumber)
                .questionText(event.content())
                .options(optionsJson)
                .correctAnswer(event.correctAnswer())
                .isCritical(Boolean.TRUE.equals(event.isCritical()))
                .explanation(event.explanation())
                .bankVersion(bankVersion)
                .sourceQuestionId(sourceQuestionId)
                .applicableLicenses(event.applicableLicenses() == null || event.applicableLicenses().isEmpty()
                        ? List.of("A1", "A", "B1", "B", "C1", "C", "D1", "D2", "D", "BE", "C1E", "CE", "D1E", "D2E", "DE")
                        : event.applicableLicenses())
                .criticalLicenses(event.criticalLicenses() != null ? event.criticalLicenses() : List.of())
                .contentBuilderQuestionId(event.contentBuilderQuestionId())
                .contentBuilderChapterId(event.chapterId())
                .chapterTitle(event.chapterTitle())
                .questionVersion(questionVersion)
                .mediaFileId(event.mediaFileId())
                .isActive(true)
                .deletedAt(null)
                .replacedByQuestionId(null)
                .build();
    }

    private void applyKafkaUpdates(
            Question target,
            TheoryContentSyncEvent event,
            String optionsJson,
            int chapterNumber,
            int questionVersion,
            String bankVersion
    ) {
        target.setBankVersion(bankVersion);
        target.setChapter(chapterNumber);
        target.setContentBuilderChapterId(event.chapterId());
        target.setChapterTitle(event.chapterTitle());
        target.setQuestionVersion(questionVersion);
        target.setQuestionText(event.content());
        target.setOptions(optionsJson);
        target.setCorrectAnswer(event.correctAnswer());
        target.setIsCritical(Boolean.TRUE.equals(event.isCritical()));
        target.setExplanation(event.explanation());
        target.setApplicableLicenses(event.applicableLicenses() == null || event.applicableLicenses().isEmpty()
                ? List.of("A1", "A", "B1", "B", "C1", "C", "D1", "D2", "D", "BE", "C1E", "CE", "D1E", "D2E", "DE")
                : event.applicableLicenses());
        target.setCriticalLicenses(event.criticalLicenses() != null ? event.criticalLicenses() : List.of());
        target.setMediaFileId(event.mediaFileId());
        target.setIsActive(true);
        target.setDeletedAt(null);
    }

    private String serializeKafkaOptions(TheoryContentSyncEvent event) {
        List<Map<String, Object>> normalized = new ArrayList<>();
        for (TheoryContentSyncEvent.OptionPayload opt : event.options()) {
            normalized.add(Map.of("label", opt.key(), "text", opt.text()));
        }
        try {
            return objectMapper.writeValueAsString(normalized);
        } catch (JsonProcessingException ex) {
            throw BusinessException.of(
                    "INVALID_SYNC_OPTIONS",
                    "Cannot serialize Kafka options for question " + event.contentBuilderQuestionId(),
                    HttpStatus.BAD_REQUEST
            );
        }
    }

    @Transactional(readOnly = true)
    public ImpactReport checkImpact(UUID cbQuestionId) {
        if (cbQuestionId == null) {
            throw BusinessException.badRequest("cbQuestionId is required");
        }
        Question question = questionRepository.findByContentBuilderQuestionId(cbQuestionId).orElse(null);
        if (question == null) {
            return new ImpactReport(cbQuestionId, false, false, List.of(), List.of(), null);
        }

        List<PresetWarning> affectedPresets = jdbcTemplate.query("""
                SELECT s.id, s.code, s.title, s.license_class, pq.question_id
                FROM preset_exam_set_questions pq
                JOIN preset_exam_sets s ON s.id = pq.preset_exam_set_id
                WHERE pq.question_id = ?
                  AND s.bank_version = ?
                  AND s.status = 'PUBLISHED'
                ORDER BY s.license_class, s.display_order, s.code
                """,
                (rs, rowNum) -> new PresetWarning(
                        rs.getObject("id", UUID.class),
                        rs.getString("code"),
                        rs.getString("title"),
                        rs.getString("license_class"),
                        1,
                        List.of(rs.getInt("question_id"))
                ),
                question.getId(),
                question.getBankVersion()
        );

        List<QuotaWarning> quotaRisks = findQuotaRisksExcludingQuestion(question);
        boolean required = !affectedPresets.isEmpty() || !quotaRisks.isEmpty();
        String message = required
                ? "Câu hỏi đang thuộc " + affectedPresets.size() + " bộ đề cố định hoặc làm thiếu ma trận đề; sau khi ẩn/xóa bắt buộc phải thêm câu hỏi thay thế."
                : null;

        return new ImpactReport(cbQuestionId, true, required, affectedPresets, quotaRisks, message);
    }

    @Transactional(readOnly = true)
    public WarningsReport getWarnings() {
        return buildWarningsReport();
    }

    @Transactional
    public PresetReplacementResult replacePresetQuestion(UUID presetSetId, Integer oldQuestionId, Integer newQuestionId) {
        if (presetSetId == null || oldQuestionId == null || newQuestionId == null) {
            throw BusinessException.badRequest("presetSetId, oldQuestionId and newQuestionId are required");
        }
        if (Objects.equals(oldQuestionId, newQuestionId)) {
            throw BusinessException.badRequest("Replacement question must differ from the old question");
        }

        PresetExamSet preset = presetExamSetRepository.findById(presetSetId)
                .orElseThrow(() -> BusinessException.notFound("Preset exam set not found"));
        if (preset.getStatus() != PresetExamSetStatus.PUBLISHED) {
            throw BusinessException.conflict("Only PUBLISHED preset sets support missing-question replacement");
        }

        Question oldQuestion = questionRepository.findById(oldQuestionId)
                .orElseThrow(() -> BusinessException.notFound("Old question not found: " + oldQuestionId));
        if (!Boolean.FALSE.equals(oldQuestion.getIsActive())) {
            throw BusinessException.conflict("Question " + oldQuestionId + " is still active; only removed/inactive questions can be replaced directly");
        }

        Question newQuestion = questionRepository.findById(newQuestionId)
                .filter(q -> !Boolean.FALSE.equals(q.getIsActive()))
                .orElseThrow(() -> BusinessException.notFound("Replacement question not found or inactive: " + newQuestionId));
        if (newQuestion.getBankVersion() == null || "legacy-v1".equalsIgnoreCase(newQuestion.getBankVersion())) {
            throw BusinessException.badRequest("Replacement question cannot belong to legacy bank");
        }

        Integer existingEntry = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM preset_exam_set_questions WHERE preset_exam_set_id = ? AND question_id = ?",
                Integer.class,
                presetSetId,
                oldQuestionId
        );
        if (existingEntry == null || existingEntry == 0) {
            throw BusinessException.notFound("Old question " + oldQuestionId + " does not belong to preset " + presetSetId);
        }

        jdbcTemplate.queryForObject("SELECT set_config('dts.allow_preset_question_replace', 'true', true)", String.class);
        jdbcTemplate.update(
                "UPDATE preset_exam_set_questions SET question_id = ? WHERE preset_exam_set_id = ? AND question_id = ?",
                newQuestionId,
                presetSetId,
                oldQuestionId
        );

        presetExamSetValidator.validate(preset);
        refreshPresetMissingFlags();
        PresetExamSet updated = presetExamSetRepository.findById(presetSetId).orElse(preset);

        return new PresetReplacementResult(
                updated.getId(),
                updated.getCode(),
                oldQuestionId,
                newQuestionId,
                updated.isHasMissingQuestions()
        );
    }

    private boolean applyUpdates(Question target, RemoteQuestion item, String optionsJson) {
        boolean changed = !Objects.equals(target.getChapter(), item.chapter())
                || !Objects.equals(target.getQuestionText(), item.questionText())
                || !Objects.equals(target.getOptions(), optionsJson)
                || !Objects.equals(target.getCorrectAnswer(), item.correctAnswer())
                || !Objects.equals(target.getIsCritical(), item.isCritical())
                || !Objects.equals(target.getExplanation(), item.explanation())
                || !Objects.equals(target.getApplicableLicenses(), item.applicableLicenses())
                || !Objects.equals(target.getCriticalLicenses(), item.criticalLicenses())
                || !Objects.equals(target.getContentBuilderQuestionId(), item.contentBuilderQuestionId())
                || !Objects.equals(target.getMediaFileId(), item.mediaFileId())
                || !Boolean.TRUE.equals(target.getIsActive())
                || target.getDeletedAt() != null;

        target.setChapter(item.chapter());
        target.setQuestionText(item.questionText());
        target.setOptions(optionsJson);
        target.setCorrectAnswer(item.correctAnswer());
        target.setIsCritical(item.isCritical());
        target.setExplanation(item.explanation());
        target.setApplicableLicenses(item.applicableLicenses());
        target.setCriticalLicenses(item.criticalLicenses() != null ? item.criticalLicenses() : List.of());
        target.setContentBuilderQuestionId(item.contentBuilderQuestionId());
        target.setMediaFileId(item.mediaFileId());
        target.setIsActive(true);
        target.setDeletedAt(null);
        return changed;
    }

    private boolean hasAnyReference(Integer questionId) {
        Boolean referenced = jdbcTemplate.queryForObject("""
                SELECT (
                    EXISTS(SELECT 1 FROM exam_answers WHERE question_id = ?)
                    OR EXISTS(SELECT 1 FROM exams WHERE critical_question_id = ? OR ? = ANY(question_ids))
                    OR EXISTS(SELECT 1 FROM preset_exam_set_questions WHERE question_id = ?)
                    OR EXISTS(SELECT 1 FROM critical_question_sessions WHERE current_question_id = ?)
                    OR EXISTS(SELECT 1 FROM wrong_question_review_sessions WHERE current_question_id = ? OR question_ids @> to_jsonb(?::int))
                )
                """,
                Boolean.class,
                questionId, questionId, questionId, questionId, questionId, questionId, questionId
        );
        return Boolean.TRUE.equals(referenced);
    }

    private void refreshPresetMissingFlags() {
        jdbcTemplate.update("""
                UPDATE preset_exam_sets s
                SET has_missing_questions = CASE
                        WHEN s.status IN ('PUBLISHED', 'DRAFT') THEN EXISTS(
                            SELECT 1
                            FROM preset_exam_set_questions pq
                            JOIN questions q ON q.id = pq.question_id
                            WHERE pq.preset_exam_set_id = s.id
                              AND q.is_active = FALSE
                        )
                        ELSE FALSE
                    END,
                    updated_at = NOW()
                WHERE s.bank_version <> 'legacy-v1'
                  AND s.has_missing_questions IS DISTINCT FROM (
                      CASE
                          WHEN s.status IN ('PUBLISHED', 'DRAFT') THEN EXISTS(
                              SELECT 1
                              FROM preset_exam_set_questions pq
                              JOIN questions q ON q.id = pq.question_id
                              WHERE pq.preset_exam_set_id = s.id
                                AND q.is_active = FALSE
                          )
                          ELSE FALSE
                      END
                  )
                """
        );
    }

    private WarningsReport buildWarningsReport() {
        Map<UUID, PresetWarningBuilder> byPreset = new HashMap<>();
        jdbcTemplate.query("""
                SELECT s.id, s.code, s.title, s.license_class, pq.question_id
                FROM preset_exam_set_questions pq
                JOIN preset_exam_sets s ON s.id = pq.preset_exam_set_id
                JOIN questions q ON q.id = pq.question_id
                WHERE s.bank_version <> 'legacy-v1'
                  AND s.status = 'PUBLISHED'
                  AND q.is_active = FALSE
                ORDER BY s.license_class, s.display_order, s.code, pq.question_order
                """,
                rs -> {
                    UUID id = rs.getObject("id", UUID.class);
                    PresetWarningBuilder builder = byPreset.computeIfAbsent(id, ignored -> {
                        try {
                            return new PresetWarningBuilder(
                                    id,
                                    rs.getString("code"),
                                    rs.getString("title"),
                                    rs.getString("license_class")
                            );
                        } catch (java.sql.SQLException ex) {
                            throw new IllegalStateException(ex);
                        }
                    });
                    builder.missingQuestionIds.add(rs.getInt("question_id"));
                }
        );
        List<PresetWarning> affectedPresets = byPreset.values().stream()
                .map(PresetWarningBuilder::build)
                .toList();
        List<QuotaWarning> quotaWarnings = findQuotaRisksExcludingQuestion(null);
        return new WarningsReport(!affectedPresets.isEmpty() || !quotaWarnings.isEmpty(), affectedPresets, quotaWarnings);
    }

    private List<QuotaWarning> findQuotaRisksExcludingQuestion(Question excluded) {
        List<Question> activeQuestions = questionRepository.findByBankVersion(CurrentQuestionBank.currentVersion()).stream()
                .filter(q -> !Boolean.FALSE.equals(q.getIsActive()))
                .filter(q -> excluded == null || !Objects.equals(q.getId(), excluded.getId()))
                .toList();

        List<QuotaWarning> warnings = new ArrayList<>();
        for (String license : ExamMatrix.supportedClasses()) {
            ExamMatrix.Rule rule = ExamMatrix.forClass(license);
            long criticalCount = activeQuestions.stream()
                    .filter(q -> q.getApplicableLicenses() != null && q.getApplicableLicenses().contains(license))
                    .filter(q -> Boolean.TRUE.equals(q.getIsCritical())
                            && q.getCriticalLicenses() != null
                            && q.getCriticalLicenses().contains(license))
                    .count();
            if (criticalCount < 1) {
                warnings.add(new QuotaWarning(license, 0, 0, 0, criticalCount, 1));
            }
            for (Map.Entry<Integer, Integer> entry : rule.ordinaryByChapter().entrySet()) {
                int chapter = entry.getKey();
                int required = entry.getValue();
                long ordinaryAvailable = activeQuestions.stream()
                        .filter(q -> rule.chaptersFor(chapter).contains(q.getChapter()))
                        .filter(q -> q.getApplicableLicenses() != null && q.getApplicableLicenses().contains(license))
                        .filter(q -> q.getCriticalLicenses() == null || !q.getCriticalLicenses().contains(license))
                        .count();
                if (ordinaryAvailable < required) {
                    warnings.add(new QuotaWarning(license, chapter, ordinaryAvailable, required, criticalCount, 1));
                }
            }
        }
        return warnings;
    }

    private String serializeOptions(RemoteQuestion item) {
        try {
            return objectMapper.writeValueAsString(item.options());
        } catch (JsonProcessingException ex) {
            throw BusinessException.of(
                    "INVALID_SYNC_OPTIONS",
                    "Cannot serialize options for question " + item.contentBuilderQuestionId(),
                    HttpStatus.BAD_GATEWAY
            );
        }
    }

    private void evictCaches() {
        if (cacheManager == null) {
            return;
        }
        for (String name : cacheManager.getCacheNames()) {
            Cache cache = cacheManager.getCache(name);
            if (cache != null) {
                cache.clear();
            }
        }
    }

    private static final class PresetWarningBuilder {
        final UUID id;
        final String code;
        final String title;
        final String licenseClass;
        final List<Integer> missingQuestionIds = new ArrayList<>();

        PresetWarningBuilder(UUID id, String code, String title, String licenseClass) {
            this.id = id;
            this.code = code;
            this.title = title;
            this.licenseClass = licenseClass;
        }

        PresetWarning build() {
            return new PresetWarning(id, code, title, licenseClass, missingQuestionIds.size(), List.copyOf(missingQuestionIds));
        }
    }

    public record PresetWarning(
            UUID presetSetId,
            String code,
            String title,
            String licenseClass,
            int missingCount,
            List<Integer> missingQuestionIds
    ) {}

    public record QuotaWarning(
            String licenseClass,
            int chapter,
            long activeOrdinaryCount,
            int requiredOrdinaryCount,
            long activeCriticalCount,
            int requiredCriticalCount
    ) {}

    public record WarningsReport(
            boolean replacementRequired,
            List<PresetWarning> affectedPresets,
            List<QuotaWarning> quotaWarnings
    ) {}

    public record ImpactReport(
            UUID contentBuilderQuestionId,
            boolean foundInPractice,
            boolean replacementRequired,
            List<PresetWarning> affectedPresets,
            List<QuotaWarning> quotaRisks,
            String warningMessage
    ) {}

    public record SyncReport(
            String bankVersion,
            int totalFromSource,
            int inserted,
            int updated,
            int deleted,
            int deactivated,
            boolean replacementRequired,
            List<PresetWarning> affectedPresets,
            List<QuotaWarning> quotaWarnings
    ) {}

    public record PresetReplacementResult(
            UUID presetSetId,
            String code,
            Integer replacedQuestionId,
            Integer newQuestionId,
            boolean hasMissingQuestions
    ) {}
}
