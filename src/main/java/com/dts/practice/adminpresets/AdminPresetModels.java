package com.dts.practice.adminpresets;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Public administrator contracts backed directly by preset_exam_sets and questions (0 new tables). */
public final class AdminPresetModels {
    private AdminPresetModels() {}

    public record Create(String code, String title, String licenseClass, Integer displayOrder, Integer durationMinutes) {
        public Create(String code, String title, String licenseClass, Integer displayOrder) {
            this(code, title, licenseClass, displayOrder, null);
        }
    }

    public record Edit(long expectedRevision, String code, String title, Integer displayOrder, Integer durationMinutes) {
        public Edit(long expectedRevision, String code, String title, Integer displayOrder) {
            this(expectedRevision, code, title, displayOrder, null);
        }
    }

    public record Questions(long expectedRevision, List<Integer> sourceQuestionIds, List<Integer> questionIds) {
        public Questions(long expectedRevision, List<Integer> sourceQuestionIds) {
            this(expectedRevision, sourceQuestionIds, null);
        }
    }

    public record ChapterPickItem(UUID chapterId, Integer chapter, Integer count, Boolean selectAll) {}

    public record PickRandomRequest(
            List<ChapterPickItem> chapters,
            Boolean replaceExisting,
            Integer durationMinutes,
            Boolean standardMatrix
    ) {
        public PickRandomRequest(List<ChapterPickItem> chapters, Boolean replaceExisting,
                                 Integer durationMinutes) {
            this(chapters, replaceExisting, durationMinutes, false);
        }
    }

    public record BuilderChapter(
            String key,
            UUID chapterId,
            int chapterNumber,
            String chapterTitle,
            long availableCount,
            long criticalCount
    ) {}

    public record DurationUpdate(Integer durationMinutes) {}

    public record PresetQuestionOption(String label, String text) {}

    public record PresetQuestionItem(
            int order,
            int questionId,
            int sourceQuestionId,
            int chapter,
            UUID chapterId,
            String chapterTitle,
            String questionText,
            boolean active,
            boolean criticalForLicense,
            Integer replacedByQuestionId,
            Integer replacedBySourceQuestionId,
            String replacedByQuestionText,
            List<PresetQuestionOption> options,
            String correctAnswer,
            String explanation,
            String imageUrl
    ) {
        public PresetQuestionItem(
                int order,
                int questionId,
                int sourceQuestionId,
                int chapter,
                UUID chapterId,
                String chapterTitle,
                String questionText,
                boolean active,
                boolean criticalForLicense,
                Integer replacedByQuestionId,
                Integer replacedBySourceQuestionId,
                String replacedByQuestionText
        ) {
            this(order, questionId, sourceQuestionId, chapter, chapterId, chapterTitle, questionText,
                    active, criticalForLicense, replacedByQuestionId, replacedBySourceQuestionId,
                    replacedByQuestionText, List.of(), null, null, null);
        }
    }

    public record Summary(UUID id, UUID logicalSetId, UUID sourcePublishedSetId,
                          String code, String title, String licenseClass, String bankVersion,
                          int versionNumber, int totalQuestions, int durationMinutes,
                          int displayOrder, String status, long revision,
                          String validationStatus, Instant updatedAt, boolean canPublish,
                          boolean hasMissingQuestions, boolean active,
                          int latestVersionNumber, UUID latestVersionId, List<Integer> versionNumbers) {
        public Summary(UUID id, UUID logicalSetId, UUID sourcePublishedSetId,
                       String code, String title, String licenseClass, String bankVersion,
                       int versionNumber, int totalQuestions, int durationMinutes,
                       int displayOrder, String status, long revision,
                       String validationStatus, Instant updatedAt, boolean canPublish,
                       boolean hasMissingQuestions, boolean active) {
            this(id, logicalSetId, sourcePublishedSetId, code, title, licenseClass, bankVersion,
                    versionNumber, totalQuestions, durationMinutes, displayOrder, status,
                    revision, validationStatus, updatedAt, canPublish, hasMissingQuestions, active,
                    versionNumber, id, List.of(versionNumber));
        }

        public Summary(UUID id, UUID logicalSetId, UUID sourcePublishedSetId,
                       String code, String title, String licenseClass, String bankVersion,
                       int versionNumber, int totalQuestions, int durationMinutes,
                       int displayOrder, String status, long revision,
                       String validationStatus, Instant updatedAt, boolean canPublish) {
            this(id, logicalSetId, sourcePublishedSetId, code, title, licenseClass, bankVersion,
                    versionNumber, totalQuestions, durationMinutes, displayOrder, status,
                    revision, validationStatus, updatedAt, canPublish, false, "PUBLISHED".equals(status),
                    versionNumber, id, List.of(versionNumber));
        }
    }

    public record Detail(Summary metadata, List<Integer> sourceQuestionIds, List<PresetQuestionItem> questionItems) {
        public Detail(Summary metadata, List<Integer> sourceQuestionIds) {
            this(metadata, sourceQuestionIds, List.of());
        }
    }

    public record Page(long total, List<Summary> items, int limit, int offset) {}

    public record SelectableQuestion(int questionId, int sourceQuestionId, int chapter,
                                     UUID chapterId, String chapterTitle,
                                     String questionText, boolean criticalForLicense, boolean hasMedia) {
        public SelectableQuestion(int sourceQuestionId, int chapter, String questionText,
                                  boolean criticalForLicense, boolean hasMedia) {
            this(sourceQuestionId, sourceQuestionId, chapter, null, null, questionText, criticalForLicense, hasMedia);
        }
    }

    public record QuestionPage(long total, List<SelectableQuestion> items, int limit, int offset) {}

    public record Validation(UUID draftId, long revision, boolean valid,
                             int totalQuestions, int criticalQuestionCount,
                             String reasonCode, boolean canPublish) {}

    public record Matrix(String licenseClass, String bankVersion,
                         String matrixPolicyVersion, int totalQuestions,
                         int durationMinutes, int requiredCorrect,
                         int criticalQuestionCount, Map<Integer, Integer> chapterQuotas,
                         Instant effectiveFrom, Instant effectiveUntil,
                         boolean policyVersioned, boolean editable,
                         Map<Integer, List<Integer>> chapterGroups) {}
}
