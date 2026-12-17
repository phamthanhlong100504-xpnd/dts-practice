package com.dts.practice.adminpresets;

import com.dts.practice.adminpresets.AdminPresetModels.*;
import com.dts.practice.entity.PresetExamSet;
import com.dts.practice.entity.PresetExamSetQuestion;
import com.dts.practice.enums.PresetExamSetStatus;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.service.CurrentQuestionBank;
import com.dts.practice.service.ExamMatrix;
import com.dts.practice.service.PresetExamSetValidator;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Direct preset administration on preset_exam_sets & preset_exam_set_questions (0 new tables, 0 audit tables).
 */
@Service
public class AdminPresetService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<Map<String, Object>>> OPTIONS_TYPE = new TypeReference<>() {};
    private static final String SELECT_COLS = "p.id, p.logical_set_id, p.source_version_id, p.code, p.title, "
            + "p.license_class, p.bank_version, p.version_number, p.total_questions, p.duration_minutes, "
            + "p.display_order, p.status, p.has_missing_questions, p.is_active, p.updated_at";

    private final JdbcTemplate jdbc;
    private final PresetExamSetValidator validator;

    public AdminPresetService(JdbcTemplate jdbc, PresetExamSetValidator validator) {
        this.jdbc = jdbc;
        this.validator = validator;
    }

    @Transactional(readOnly = true)
    public Page list(String licenseClass, String bankVersion, String status, String search, int limit, int offset) {
        return list(licenseClass, bankVersion, status, "ACTIVE", search, limit, offset);
    }

    @Transactional(readOnly = true)
    public Page list(
            String licenseClass,
            String bankVersion,
            String status,
            String scope,
            String search,
            int limit,
            int offset
    ) {
        int take = Math.max(1, Math.min(100, limit));
        int skip = Math.max(0, offset);
        String lic = blankToNull(licenseClass);
        String bank = blankToNull(bankVersion);
        String st = blankToNull(status);
        String rawScope = blankToNull(scope);
        String effectiveScope = "ARCHIVED".equalsIgnoreCase(st)
                ? "ARCHIVED"
                : ("ARCHIVED".equalsIgnoreCase(rawScope)
                        ? "ARCHIVED"
                        : ("ALL".equalsIgnoreCase(rawScope) ? "ALL" : "ACTIVE"));
        if ("ACTIVE".equals(effectiveScope) && "ARCHIVED".equalsIgnoreCase(st)) {
            st = null;
        }
        String like = "%" + (search == null ? "" : search.trim().toLowerCase(Locale.ROOT)) + "%";

        StringBuilder where = new StringBuilder(" WHERE (CAST(? AS text) IS NULL OR p.license_class = ?) ")
                .append("AND (CAST(? AS text) IS NULL OR p.bank_version = ?) ")
                .append("AND (CAST(? AS text) IS NULL OR p.status = ?) ")
                .append("AND (lower(p.code) LIKE ? OR lower(p.title) LIKE ?) ");

        if ("ARCHIVED".equals(effectiveScope)) {
            where.append("AND p.status = 'ARCHIVED' ");
        } else if ("ACTIVE".equals(effectiveScope)) {
            where.append("AND p.status <> 'ARCHIVED' ");
            if (st == null) {
                where.append("AND NOT EXISTS (SELECT 1 FROM preset_exam_sets newer ")
                        .append("WHERE newer.logical_set_id = p.logical_set_id ")
                        .append("AND newer.status <> 'ARCHIVED' ")
                        .append("AND newer.version_number > p.version_number) ");
            }
        }

        String orderBy = switch (effectiveScope) {
            case "ARCHIVED" -> " ORDER BY p.updated_at DESC, p.license_class ASC, p.code ASC, p.version_number DESC, p.id ";
            case "ACTIVE" -> """
                     ORDER BY p.display_order ASC,
                         (SELECT first_version.created_at FROM preset_exam_sets first_version
                          WHERE first_version.logical_set_id = p.logical_set_id
                          ORDER BY first_version.version_number ASC LIMIT 1) DESC,
                         p.license_class ASC, p.code ASC, p.version_number DESC, p.id
                    """;
            default -> " ORDER BY p.has_missing_questions DESC, p.license_class ASC, p.display_order ASC, p.code ASC, p.version_number DESC, p.id ";
        };

        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM preset_exam_sets p" + where,
                Long.class,
                lic, lic, bank, bank, st, st, like, like
        );
        List<Summary> items = jdbc.query(
                "SELECT " + SELECT_COLS + " FROM preset_exam_sets p" + where + orderBy + "LIMIT ? OFFSET ?",
                SUMMARY_MAPPER,
                lic, lic, bank, bank, st, st, like, like, take, skip
        );
        return new Page(total == null ? 0L : total, enrichVersionMetadata(items), take, skip);
    }

    @Transactional(readOnly = true)
    public Detail detail(UUID id) {
        List<Summary> found = jdbc.query(
                "SELECT " + SELECT_COLS + " FROM preset_exam_sets p WHERE p.id = ?",
                SUMMARY_MAPPER,
                id
        );
        if (found.isEmpty()) {
            throw BusinessException.notFound("Preset not found");
        }
        Summary meta = enrichVersionMetadata(found).getFirst();
        List<PresetQuestionItem> questionItems = loadQuestionItems(id, meta.licenseClass());
        List<Integer> sourceIds = questionItems.stream().map(PresetQuestionItem::sourceQuestionId).toList();
        return new Detail(meta, sourceIds, questionItems);
    }

    @Transactional
    public Detail create(Create input, UUID actor) {
        String license = license(input.licenseClass());
        UUID logical = UUID.randomUUID();
        String code = input.code() == null ? logical.toString().replace("-", "") : checkText(input.code(), 32, "code");
        String title = checkText(input.title(), 200, "title");
        int display = input.displayOrder() == null ? 1 : positive(input.displayOrder(), "displayOrder");

        String activeBank = CurrentQuestionBank.currentVersion();
        assertUniqueCodeAndTitle(license, activeBank, code, title, null);

        ExamMatrix.Rule rule = ExamMatrix.forClass(license);
        int duration = input.durationMinutes() != null && input.durationMinutes() >= 1 && input.durationMinutes() <= 300
                ? input.durationMinutes()
                : rule.durationMinutes();

        UUID id = UUID.randomUUID();
        Integer maxVersion = jdbc.queryForObject(
                "SELECT COALESCE(MAX(version_number), 0) FROM preset_exam_sets WHERE license_class = ? AND bank_version = ? AND code = ?",
                Integer.class, license, activeBank, code
        );
        int versionNumber = (maxVersion == null ? 0 : maxVersion) + 1;

        jdbc.update(
                "INSERT INTO preset_exam_sets(id, logical_set_id, source_version_id, version_number, code, title, "
                        + "license_class, bank_version, total_questions, duration_minutes, display_order, status, is_active, has_missing_questions) "
                        + "VALUES (?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', FALSE, FALSE)",
                id, logical, versionNumber, code, title, license, activeBank, rule.totalQuestions(), duration, display
        );
        return detail(id);
    }

    @Transactional
    public Detail cloneVersion(UUID sourceId, UUID actor) {
        Detail origin = detail(sourceId);
        Summary s = origin.metadata();
        if (s.bankVersion() == null || "legacy-v1".equalsIgnoreCase(s.bankVersion())) {
            throw BusinessException.conflict("Không thể sao chép bộ đề thuộc ngân hàng cũ.");
        }
        if ("ARCHIVED".equals(s.status())) {
            throw BusinessException.conflict("Phiên bản đã lưu trữ chỉ dùng để xem. Vui lòng thao tác trên phiên bản mới nhất.");
        }
        UUID logical = s.logicalSetId();
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?::text, 0))", rs -> {}, logical.toString());

        List<Map<String, Object>> siblings = jdbc.queryForList(
                "SELECT id, version_number, status FROM preset_exam_sets WHERE logical_set_id = ? ORDER BY version_number ASC",
                logical
        );
        int maxVersion = 0;
        Integer existingDraftVersion = null;
        for (Map<String, Object> row : siblings) {
            int ver = ((Number) row.get("version_number")).intValue();
            if (ver > maxVersion) {
                maxVersion = ver;
            }
            if ("DRAFT".equals(row.get("status"))) {
                existingDraftVersion = ver;
            }
        }
        if (existingDraftVersion != null) {
            throw BusinessException.conflict("Bộ đề đang có bản nháp mới nhất chưa công bố (Phiên bản "
                    + existingDraftVersion + "). Vui lòng chỉnh sửa trực tiếp trên bản nháp đó.");
        }
        if (s.versionNumber() < maxVersion) {
            throw BusinessException.conflict("Chỉ được tạo bản nháp mới từ phiên bản mới nhất (Phiên bản "
                    + maxVersion + ").");
        }
        int ver = Math.max(2, maxVersion + 1);
        UUID draftId = UUID.randomUUID();

        List<PresetQuestionItem> validEntries = origin.questionItems().stream()
                .filter(PresetQuestionItem::active)
                .toList();
        int initialTotal = validEntries.isEmpty() ? Math.max(1, s.totalQuestions()) : validEntries.size();

        jdbc.update(
                "INSERT INTO preset_exam_sets(id, logical_set_id, source_version_id, version_number, code, title, "
                        + "license_class, bank_version, total_questions, duration_minutes, display_order, status, is_active, has_missing_questions) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', FALSE, FALSE)",
                draftId, logical, sourceId, ver, s.code(), s.title(), s.licenseClass(), s.bankVersion(),
                initialTotal, s.durationMinutes(), s.displayOrder()
        );

        for (int i = 0; i < validEntries.size(); i++) {
            jdbc.update(
                    "INSERT INTO preset_exam_set_questions(preset_exam_set_id, question_order, question_id) VALUES (?, ?, ?)",
                    draftId, i + 1, validEntries.get(i).questionId()
            );
        }
        return detail(draftId);
    }

    @Transactional
    public Detail edit(UUID id, Edit patch, UUID actor) {
        Summary old = lockDraft(id);
        String code = checkText(patch.code(), 32, "code");
        String title = checkText(patch.title(), 200, "title");
        int order = positive(patch.displayOrder(), "displayOrder");
        int duration = patch.durationMinutes() != null && patch.durationMinutes() >= 1 && patch.durationMinutes() <= 300
                ? patch.durationMinutes()
                : old.durationMinutes();
        assertUniqueCodeAndTitle(old.licenseClass(), old.bankVersion(), code, title, old.logicalSetId());

        jdbc.update(
                "UPDATE preset_exam_sets SET code = ?, title = ?, display_order = ?, duration_minutes = ?, updated_at = NOW() "
                        + "WHERE id = ? AND status = 'DRAFT'",
                code, title, order, duration, id
        );
        return detail(id);
    }

    @Transactional
    public void deleteDraft(UUID id) {
        Summary draft = lockDraft(id);
        if (draft.active()) {
            throw BusinessException.conflict("Không thể xóa bộ đề đang kích hoạt.");
        }
        Long examCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM exams WHERE preset_exam_set_id = ?",
                Long.class, id
        );
        if (examCount != null && examCount > 0L) {
            throw BusinessException.conflict("Không thể xóa bản nháp đã phát sinh lượt thi.");
        }
        jdbc.update("DELETE FROM preset_exam_set_questions WHERE preset_exam_set_id = ?", id);
        jdbc.update("DELETE FROM preset_exam_sets WHERE id = ? AND status = 'DRAFT'", id);
    }

    private void assertUniqueCodeAndTitle(
            String licenseClass,
            String bankVersion,
            String code,
            String title,
            UUID excludeLogicalSetId
    ) {
        Long duplicateCode = excludeLogicalSetId == null
                ? jdbc.queryForObject(
                        "SELECT COUNT(*) FROM preset_exam_sets WHERE code = ? AND license_class = ? AND bank_version = ? AND status IN ('DRAFT', 'PUBLISHED')",
                        Long.class, code, licenseClass, bankVersion)
                : jdbc.queryForObject(
                        "SELECT COUNT(*) FROM preset_exam_sets WHERE code = ? AND license_class = ? AND bank_version = ? AND status IN ('DRAFT', 'PUBLISHED') AND logical_set_id <> ?",
                        Long.class, code, licenseClass, bankVersion, excludeLogicalSetId);
        if (duplicateCode != null && duplicateCode > 0L) {
            throw BusinessException.conflict("Mã bộ đề đã tồn tại trong danh sách đang hoạt động hoặc bản nháp.");
        }
        Long duplicateTitle = excludeLogicalSetId == null
                ? jdbc.queryForObject(
                        "SELECT COUNT(*) FROM preset_exam_sets WHERE license_class = ? AND bank_version = ? AND status IN ('DRAFT', 'PUBLISHED') AND lower(btrim(title)) = lower(btrim(?))",
                        Long.class, licenseClass, bankVersion, title)
                : jdbc.queryForObject(
                        "SELECT COUNT(*) FROM preset_exam_sets WHERE license_class = ? AND bank_version = ? AND status IN ('DRAFT', 'PUBLISHED') AND logical_set_id <> ? AND lower(btrim(title)) = lower(btrim(?))",
                        Long.class, licenseClass, bankVersion, excludeLogicalSetId, title);
        if (duplicateTitle != null && duplicateTitle > 0L) {
            throw BusinessException.conflict("Tên bộ đề đã tồn tại trong hạng " + licenseClass + ". Vui lòng chọn tên khác.");
        }
    }

    @Transactional
    public Detail updateDuration(UUID id, Integer durationMinutes) {
        if (durationMinutes == null || durationMinutes < 1 || durationMinutes > 300) {
            throw BusinessException.badRequest("Thời gian làm bài phải từ 1 đến 300 phút.");
        }
        List<Summary> found = jdbc.query(
                "SELECT " + SELECT_COLS + " FROM preset_exam_sets p WHERE p.id = ? FOR UPDATE",
                SUMMARY_MAPPER, id
        );
        if (found.isEmpty()) {
            throw BusinessException.notFound("Preset not found");
        }
        Summary current = found.getFirst();
        if ("ARCHIVED".equals(current.status())) {
            throw BusinessException.conflict("Không thể chỉnh sửa thời gian của bộ đề đã lưu trữ.");
        }
        jdbc.update(
                "UPDATE preset_exam_sets SET duration_minutes = ?, updated_at = NOW() WHERE id = ?",
                durationMinutes, id
        );
        return detail(id);
    }

    @Transactional
    public Detail questions(UUID id, Questions request, UUID actor) {
        Summary old = lockDraft(id);
        List<Integer> resolvedQuestionIds = resolveSubmittedQuestionIds(old.licenseClass(), request);
        if (resolvedQuestionIds.isEmpty() || resolvedQuestionIds.size() > 200) {
            throw BusinessException.badRequest("Số câu hỏi trong bộ đề phải từ 1 đến 200.");
        }
        replaceDraftQuestionEntries(id, resolvedQuestionIds);
        return detail(id);
    }

    @Transactional
    public Detail pickRandom(UUID id, PickRandomRequest request, UUID actor) {
        Summary old = lockDraft(id);
        if (request != null && Boolean.TRUE.equals(request.standardMatrix())) {
            return pickByStandardMatrix(old, request);
        }
        if (request == null || request.chapters() == null || request.chapters().isEmpty()) {
            throw BusinessException.badRequest("Vui lòng chọn ít nhất 1 chương và số lượng câu hỏi.");
        }

        Set<Integer> picked = new LinkedHashSet<>();
        if (Boolean.FALSE.equals(request.replaceExisting())) {
            picked.addAll(jdbc.query(
                    "SELECT pq.question_id FROM preset_exam_set_questions pq JOIN questions q ON q.id = pq.question_id "
                            + "WHERE pq.preset_exam_set_id = ? AND q.is_active = TRUE ORDER BY pq.question_order",
                    (rs, rowNum) -> rs.getInt(1),
                    id
            ));
        }

        for (ChapterPickItem pick : request.chapters()) {
            boolean selectAll = Boolean.TRUE.equals(pick.selectAll());
            int count = pick.count() == null ? 0 : pick.count();
            if (!selectAll && count <= 0) {
                continue;
            }
            if (pick.chapterId() == null && pick.chapter() == null) {
                throw BusinessException.badRequest("Thiếu thông tin chương cần bốc ngẫu nhiên.");
            }

            List<Integer> candidates;
            String activeBank = CurrentQuestionBank.currentVersion();
            if (pick.chapterId() != null) {
                candidates = jdbc.query(
                        "SELECT id FROM questions WHERE bank_version = ? AND is_active = TRUE AND deleted_at IS NULL "
                                + "AND content_builder_chapter_id = ? AND jsonb_exists(applicable_licenses, ?) "
                                + "ORDER BY source_question_id, id",
                        (rs, r) -> rs.getInt(1),
                        activeBank, pick.chapterId(), old.licenseClass()
                );
            } else {
                candidates = jdbc.query(
                        "SELECT id FROM questions WHERE bank_version = ? AND is_active = TRUE AND deleted_at IS NULL "
                                + "AND chapter = ? AND jsonb_exists(applicable_licenses, ?) "
                                + "ORDER BY source_question_id, id",
                        (rs, r) -> rs.getInt(1),
                        activeBank, pick.chapter(), old.licenseClass()
                );
            }

            List<Integer> available = candidates.stream().filter(qId -> !picked.contains(qId)).toList();
            if (!selectAll && available.size() < count) {
                throw BusinessException.badRequest(
                        "Chương " + (pick.chapter() != null ? pick.chapter() : pick.chapterId())
                                + " chỉ còn " + available.size() + " câu khả dụng (cần " + count + " câu)."
                );
            }
            List<Integer> pool = new ArrayList<>(available);
            if (!selectAll) {
                Collections.shuffle(pool);
                pool = pool.subList(0, count);
            }
            picked.addAll(pool);
        }

        if (picked.isEmpty() || picked.size() > 200) {
            throw BusinessException.badRequest("Tổng số câu bốc được phải nằm trong khoảng 1 đến 200 (hiện tại: " + picked.size() + ").");
        }

        if (request.durationMinutes() != null && request.durationMinutes() >= 1 && request.durationMinutes() <= 300) {
            jdbc.update("UPDATE preset_exam_sets SET duration_minutes = ? WHERE id = ?", request.durationMinutes(), id);
        }
        replaceDraftQuestionEntries(id, new ArrayList<>(picked));
        return detail(id);
    }

    /**
     * Standard structure: one license-specific critical question and the
     * ordinary quotas from ExamMatrix, including pooled source chapters.
     * Only replaces an existing draft after every quota can be satisfied.
     */
    private Detail pickByStandardMatrix(Summary draft, PickRandomRequest request) {
        if (Boolean.FALSE.equals(request.replaceExisting())
                || (request.chapters() != null && !request.chapters().isEmpty())) {
            throw BusinessException.badRequest("Bốc đề chuẩn phải thay thế toàn bộ danh sách, không kèm chỉ tiêu tùy chỉnh.");
        }
        String bank = CurrentQuestionBank.currentVersion();
        if (!CurrentQuestionBank.DEFAULT_VERSION.equals(bank)
                || !bank.equals(draft.bankVersion())) {
            throw BusinessException.conflict("Chưa có ma trận chuẩn cho ngân hàng câu hỏi này.");
        }
        String license = draft.licenseClass();
        ExamMatrix.Rule rule = ExamMatrix.forClass(license);
        if (request.durationMinutes() != null && request.durationMinutes() != rule.durationMinutes()) {
            throw BusinessException.badRequest("Thời gian đề chuẩn phải là " + rule.durationMinutes() + " phút.");
        }

        List<Integer> critical = jdbc.queryForList(
                "SELECT id FROM questions WHERE bank_version = ? AND is_active = TRUE AND deleted_at IS NULL "
                        + "AND jsonb_exists(applicable_licenses, ?) AND is_critical = TRUE "
                        + "AND jsonb_exists(COALESCE(critical_licenses, '[]'::jsonb), ?) "
                        + "ORDER BY RANDOM() LIMIT 1 FOR SHARE",
                Integer.class, bank, license, license
        );
        if (critical.size() != 1) {
            throw BusinessException.conflict("Ngân hàng thiếu câu điểm liệt cho hạng " + license + ".");
        }

        List<Integer> selected = new ArrayList<>(critical);
        for (var quota : rule.ordinaryByChapter().entrySet()) {
            List<Integer> chapters = rule.chaptersFor(quota.getKey());
            String placeholders = String.join(",", Collections.nCopies(chapters.size(), "?"));
            List<Object> args = new ArrayList<>();
            args.add(bank);
            args.add(license);
            args.add(license);
            args.addAll(chapters);
            args.add(quota.getValue());
            List<Integer> ordinary = jdbc.queryForList(
                    "SELECT id FROM questions WHERE bank_version = ? AND is_active = TRUE AND deleted_at IS NULL "
                            + "AND jsonb_exists(applicable_licenses, ?) "
                            + "AND NOT jsonb_exists(COALESCE(critical_licenses, '[]'::jsonb), ?) "
                            + "AND chapter IN (" + placeholders + ") ORDER BY RANDOM() LIMIT ? FOR SHARE",
                    Integer.class, args.toArray()
            );
            if (ordinary.size() != quota.getValue()) {
                throw BusinessException.conflict("Hạng " + license + " thiếu câu thường ở nhóm chương " + chapters + ".");
            }
            selected.addAll(ordinary);
        }
        if (selected.size() != rule.totalQuestions() || new HashSet<>(selected).size() != selected.size()) {
            throw BusinessException.conflict("Không thể tạo đề chuẩn đủ câu hỏi không trùng lặp.");
        }

        Collections.shuffle(selected);
        jdbc.update("UPDATE preset_exam_sets SET duration_minutes = ? WHERE id = ?",
                rule.durationMinutes(), draft.id());
        replaceDraftQuestionEntries(draft.id(), selected);
        return detail(draft.id());
    }

    @Transactional
    public Validation validate(UUID id, UUID actor) {
        Summary summary = lockDraft(id);
        PresetExamSet set = PresetExamSet.builder()
                .id(id)
                .code(summary.code())
                .licenseClass(summary.licenseClass())
                .bankVersion(summary.bankVersion())
                .totalQuestions(summary.totalQuestions())
                .durationMinutes(summary.durationMinutes())
                .status(PresetExamSetStatus.DRAFT)
                .build();
        List<PresetExamSetQuestion> entries = jdbc.query(
                "SELECT question_order, question_id FROM preset_exam_set_questions WHERE preset_exam_set_id = ? ORDER BY question_order",
                (rs, i) -> PresetExamSetQuestion.builder()
                        .presetExamSetId(id)
                        .questionOrder(rs.getInt("question_order"))
                        .questionId(rs.getInt("question_id"))
                        .build(),
                id
        );
        var result = validator.validateDraft(set, entries);
        int criticalCount = (int) result.questions().stream()
                .filter(q -> Boolean.TRUE.equals(q.getIsCritical())
                        && q.getCriticalLicenses() != null
                        && q.getCriticalLicenses().contains(summary.licenseClass()))
                .count();
        return new Validation(id, summary.revision(), true, result.questions().size(), criticalCount, "OK", true);
    }

    /** Reads synchronized published chapters strictly from local dts_practice.questions (0 HTTP calls to Content Builder). */
    @Transactional(readOnly = true)
    public List<BuilderChapter> builderChapters(String licenseClass) {
        String lic = license(licenseClass);
        return jdbc.query(
                "SELECT COALESCE(content_builder_chapter_id::text, 'CH-' || chapter::text) AS chapter_key, "
                        + "content_builder_chapter_id, chapter, MAX(chapter_title) AS chapter_title, "
                        + "COUNT(*) AS available_count, "
                        + "COUNT(*) FILTER (WHERE is_critical = TRUE AND jsonb_exists(COALESCE(critical_licenses, '[]'::jsonb), ?)) AS critical_count "
                        + "FROM questions "
                        + "WHERE bank_version = ? AND is_active = TRUE AND deleted_at IS NULL "
                        + "AND jsonb_exists(applicable_licenses, ?) "
                        + "GROUP BY content_builder_chapter_id, chapter "
                        + "ORDER BY chapter ASC, MAX(chapter_title) ASC NULLS LAST",
                (rs, rowNum) -> {
                    int num = rs.getInt("chapter");
                    String title = rs.getString("chapter_title");
                    if (title == null || title.isBlank()) {
                        title = num > 0 ? "Chương " + num : "Câu hỏi biên soạn (chưa gắn chương)";
                    }
                    return new BuilderChapter(
                            rs.getString("chapter_key"),
                            (UUID) rs.getObject("content_builder_chapter_id"),
                            num,
                            title,
                            rs.getLong("available_count"),
                            rs.getLong("critical_count")
                    );
                },
                lic, CurrentQuestionBank.currentVersion(), lic
        );
    }

    @Transactional(readOnly = true)
    public QuestionPage availableQuestions(
            String licenseClass,
            Integer chapter,
            Integer sourceId,
            String search,
            int limit,
            int offset
    ) {
        return availableQuestions(licenseClass, null, chapter, sourceId, search, limit, offset);
    }

    @Transactional(readOnly = true)
    public QuestionPage availableQuestions(
            String licenseClass,
            UUID chapterId,
            Integer chapter,
            Integer sourceId,
            String search,
            int limit,
            int offset
    ) {
        String lic = license(licenseClass);
        int take = Math.max(1, Math.min(100, limit));
        int skip = Math.max(0, offset);
        if (chapter != null && chapter < 0) {
            throw BusinessException.badRequest("Invalid chapter");
        }
        if (sourceId != null && sourceId < 1) {
            throw BusinessException.badRequest("Invalid sourceQuestionId");
        }
        String where = " WHERE bank_version = ? AND is_active = TRUE AND deleted_at IS NULL "
                + "AND jsonb_exists(applicable_licenses, ?) "
                + "AND (CAST(? AS uuid) IS NULL OR content_builder_chapter_id = ?) "
                + "AND (CAST(? AS integer) IS NULL OR chapter = ?) "
                + "AND (CAST(? AS integer) IS NULL OR source_question_id = ?) "
                + "AND lower(question_text) LIKE ?";
        String like = "%" + (search == null ? "" : search.trim().toLowerCase(Locale.ROOT)) + "%";
        String activeBank = CurrentQuestionBank.currentVersion();
        Long total = jdbc.queryForObject(
                "SELECT count(*) FROM questions" + where,
                Long.class,
                activeBank, lic, chapterId, chapterId, chapter, chapter, sourceId, sourceId, like
        );
        List<SelectableQuestion> items = jdbc.query(
                "SELECT id, source_question_id, chapter, content_builder_chapter_id, chapter_title, question_text, media_file_id, "
                        + "(is_critical AND jsonb_exists(COALESCE(critical_licenses, '[]'::jsonb), ?)) AS critical_here "
                        + "FROM questions" + where + " ORDER BY chapter ASC, source_question_id ASC, id ASC LIMIT ? OFFSET ?",
                (rs, i) -> new SelectableQuestion(
                        rs.getInt("id"),
                        rs.getInt("source_question_id"),
                        rs.getInt("chapter"),
                        (UUID) rs.getObject("content_builder_chapter_id"),
                        rs.getString("chapter_title"),
                        rs.getString("question_text"),
                        rs.getBoolean("critical_here"),
                        rs.getObject("media_file_id") != null
                ),
                lic, activeBank, lic, chapterId, chapterId, chapter, chapter, sourceId, sourceId, like, take, skip
        );
        return new QuestionPage(total == null ? 0L : total, items, take, skip);
    }

    @Transactional(readOnly = true)
    public Matrix matrix(String licenseClass) {
        String license = license(licenseClass);
        ExamMatrix.Rule rule = ExamMatrix.forClass(license);
        String bank = CurrentQuestionBank.currentVersion();
        if (!CurrentQuestionBank.DEFAULT_VERSION.equals(bank)) {
            throw BusinessException.conflict("Chưa có ma trận chuẩn cho ngân hàng câu hỏi này.");
        }
        return new Matrix(license, bank, ExamMatrix.policyId(), rule.totalQuestions(), rule.durationMinutes(),
                rule.requiredCorrect(), 1, new TreeMap<>(rule.ordinaryByChapter()),
                null, null, false, false, new TreeMap<>(rule.ordinaryChapterGroups()));
    }

    private List<PresetQuestionItem> loadQuestionItems(UUID presetId, String licenseClass) {
        return jdbc.query(
                "SELECT pq.question_order, q.id, q.source_question_id, q.chapter, q.content_builder_chapter_id, "
                        + "q.chapter_title, q.question_text, q.options::text AS options_json, "
                        + "q.correct_answer, q.explanation, q.image_url, q.is_active, q.replaced_by_question_id, "
                        + "(q.is_critical AND jsonb_exists(COALESCE(q.critical_licenses, '[]'::jsonb), ?)) AS critical_here "
                        + "FROM preset_exam_set_questions pq "
                        + "JOIN questions q ON q.id = pq.question_id "
                        + "WHERE pq.preset_exam_set_id = ? ORDER BY pq.question_order ASC",
                (rs, i) -> {
                    Integer directReplacement = (Integer) rs.getObject("replaced_by_question_id");
                    ReplacementTip tip = directReplacement == null ? null : resolveLatestReplacement(directReplacement);
                    return new PresetQuestionItem(
                            rs.getInt("question_order"),
                            rs.getInt("id"),
                            rs.getInt("source_question_id"),
                            rs.getInt("chapter"),
                            (UUID) rs.getObject("content_builder_chapter_id"),
                            rs.getString("chapter_title"),
                            rs.getString("question_text"),
                            rs.getBoolean("is_active"),
                            rs.getBoolean("critical_here"),
                            tip == null ? null : tip.questionId(),
                            tip == null ? null : tip.sourceQuestionId(),
                            tip == null ? null : tip.questionText(),
                            parseOptions(rs.getString("options_json")),
                            rs.getString("correct_answer"),
                            rs.getString("explanation"),
                            rs.getString("image_url")
                    );
                },
                licenseClass, presetId
        );
    }

    private List<PresetQuestionOption> parseOptions(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> list = JSON.readValue(rawJson, OPTIONS_TYPE);
            List<PresetQuestionOption> result = new ArrayList<>(list.size());
            for (int i = 0; i < list.size(); i++) {
                Map<String, Object> item = list.get(i);
                Object rawLabel = item.get("label");
                Object rawText = item.get("text");
                String label = rawLabel != null && !String.valueOf(rawLabel).isBlank()
                        ? String.valueOf(rawLabel).trim()
                        : String.valueOf((char) ('A' + i));
                String text = rawText != null ? String.valueOf(rawText) : "";
                result.add(new PresetQuestionOption(label, text));
            }
            return List.copyOf(result);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private ReplacementTip resolveLatestReplacement(Integer startId) {
        Integer cursor = startId;
        int guard = 0;
        Set<Integer> visited = new HashSet<>();
        ReplacementTip lastValid = null;
        while (cursor != null && visited.add(cursor) && guard++ < 20) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id, source_question_id, question_text, is_active, replaced_by_question_id FROM questions WHERE id = ?",
                    cursor
            );
            if (rows.isEmpty()) {
                break;
            }
            Map<String, Object> row = rows.getFirst();
            boolean active = Boolean.TRUE.equals(row.get("is_active"));
            if (active) {
                return new ReplacementTip(
                        ((Number) row.get("id")).intValue(),
                        ((Number) row.get("source_question_id")).intValue(),
                        (String) row.get("question_text")
                );
            }
            Object next = row.get("replaced_by_question_id");
            cursor = next instanceof Number n ? n.intValue() : null;
        }
        return lastValid;
    }

    private List<Integer> resolveSubmittedQuestionIds(String licenseClass, Questions request) {
        if (request == null) {
            throw BusinessException.badRequest("Question selection payload required");
        }
        List<Integer> questionIds = request.questionIds();
        if (questionIds != null && !questionIds.isEmpty()) {
            Set<Integer> unique = new LinkedHashSet<>(questionIds);
            if (unique.size() != questionIds.size()) {
                throw BusinessException.badRequest("Có câu hỏi bị trùng lặp trong danh sách.");
            }
            for (Integer qId : questionIds) {
                if (qId == null || qId < 1) {
                    throw BusinessException.badRequest("ID câu hỏi không hợp lệ.");
                }
                Integer count = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM questions WHERE id = ? AND bank_version <> 'legacy-v1' AND is_active = TRUE AND deleted_at IS NULL "
                                + "AND jsonb_exists(applicable_licenses, ?)",
                        Integer.class, qId, licenseClass
                );
                if (count == null || count == 0) {
                    throw BusinessException.conflict("Câu hỏi #" + qId + " không hoạt động hoặc không thuộc hạng " + licenseClass);
                }
            }
            return questionIds;
        }

        List<Integer> sources = Objects.requireNonNull(request.sourceQuestionIds(), "sourceQuestionIds or questionIds required");
        if (new HashSet<>(sources).size() != sources.size()) {
            throw BusinessException.badRequest("Có câu hỏi bị trùng lặp trong danh sách.");
        }
        List<Integer> resolved = new ArrayList<>();
        for (Integer source : sources) {
            if (source == null || source < 1) {
                throw BusinessException.badRequest("Invalid sourceQuestionId: " + source);
            }
            List<Integer> matched = jdbc.query(
                    "SELECT id FROM questions WHERE bank_version = ? AND source_question_id = ? AND is_active = TRUE AND deleted_at IS NULL "
                            + "AND jsonb_exists(applicable_licenses, ?)",
                    (rs, rowNum) -> rs.getInt(1),
                    CurrentQuestionBank.currentVersion(), source, licenseClass
            );
            if (matched.size() != 1) {
                throw BusinessException.conflict("Source question " + source + " is not eligible in bank/license");
            }
            resolved.add(matched.getFirst());
        }
        return resolved;
    }

    private void replaceDraftQuestionEntries(UUID presetId, List<Integer> questionIds) {
        jdbc.update("DELETE FROM preset_exam_set_questions WHERE preset_exam_set_id = ?", presetId);
        for (int i = 0; i < questionIds.size(); i++) {
            jdbc.update(
                    "INSERT INTO preset_exam_set_questions(preset_exam_set_id, question_order, question_id) VALUES (?, ?, ?)",
                    presetId, i + 1, questionIds.get(i)
            );
        }
        jdbc.update(
                "UPDATE preset_exam_sets SET total_questions = ?, has_missing_questions = FALSE, updated_at = NOW() WHERE id = ?",
                questionIds.size(), presetId
        );
    }

    private Summary lockDraft(UUID id) {
        List<Summary> found = jdbc.query(
                "SELECT " + SELECT_COLS + " FROM preset_exam_sets p WHERE p.id = ? FOR UPDATE",
                SUMMARY_MAPPER, id
        );
        if (found.isEmpty()) {
            throw BusinessException.notFound("Preset not found");
        }
        Summary summary = found.getFirst();
        if (!"DRAFT".equals(summary.status())) {
            throw BusinessException.conflict("Chỉ có thể chỉnh sửa bộ đề ở trạng thái Bản nháp (DRAFT).");
        }
        return summary;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String checkText(String value, int max, String name) {
        if (value == null || value.isBlank() || value.strip().length() > max) {
            throw BusinessException.badRequest("Invalid " + name);
        }
        return value.strip();
    }

    private static int positive(Integer number, String label) {
        if (number == null || number < 1) {
            throw BusinessException.badRequest("Invalid " + label);
        }
        return number;
    }

    private static String license(String input) {
        if (input == null) {
            throw BusinessException.badRequest("licenseClass required");
        }
        String normalized = input.strip().toUpperCase(Locale.ROOT);
        ExamMatrix.forClass(normalized);
        return normalized;
    }

    private List<Summary> enrichVersionMetadata(List<Summary> items) {
        if (items.isEmpty()) {
            return items;
        }
        List<UUID> logicalIds = items.stream()
                .map(Summary::logicalSetId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (logicalIds.isEmpty()) {
            return items;
        }
        String placeholders = String.join(",", Collections.nCopies(logicalIds.size(), "?"));
        Map<UUID, List<Integer>> versionsByLogical = new HashMap<>();
        Map<UUID, UUID> latestIdByLogical = new HashMap<>();
        Map<UUID, Integer> latestVerByLogical = new HashMap<>();
        jdbc.query(
                "SELECT id, logical_set_id, version_number FROM preset_exam_sets "
                        + "WHERE logical_set_id IN (" + placeholders + ") ORDER BY version_number ASC",
                rs -> {
                    UUID logicalId = (UUID) rs.getObject("logical_set_id");
                    UUID rowId = (UUID) rs.getObject("id");
                    int verNum = rs.getInt("version_number");
                    versionsByLogical.computeIfAbsent(logicalId, k -> new ArrayList<>()).add(verNum);
                    latestVerByLogical.put(logicalId, verNum);
                    latestIdByLogical.put(logicalId, rowId);
                },
                logicalIds.toArray()
        );

        List<Summary> enriched = new ArrayList<>(items.size());
        for (Summary item : items) {
            List<Integer> vers = versionsByLogical.getOrDefault(item.logicalSetId(), List.of(item.versionNumber()));
            int latestVer = latestVerByLogical.getOrDefault(item.logicalSetId(), item.versionNumber());
            UUID latestId = latestIdByLogical.getOrDefault(item.logicalSetId(), item.id());
            enriched.add(new Summary(
                    item.id(), item.logicalSetId(), item.sourcePublishedSetId(),
                    item.code(), item.title(), item.licenseClass(), item.bankVersion(),
                    item.versionNumber(), item.totalQuestions(), item.durationMinutes(),
                    item.displayOrder(), item.status(), item.revision(),
                    item.validationStatus(), item.updatedAt(), item.canPublish(),
                    item.hasMissingQuestions(), item.active(),
                    latestVer, latestId, List.copyOf(vers)
            ));
        }
        return enriched;
    }

    private record ReplacementTip(int questionId, int sourceQuestionId, String questionText) {}

    private static final RowMapper<Summary> SUMMARY_MAPPER = (rs, i) -> {
        String status = rs.getString("status");
        boolean isArchived = "ARCHIVED".equals(status);
        boolean hasMissing = !isArchived && rs.getBoolean("has_missing_questions");
        boolean isActive = rs.getBoolean("is_active");
        boolean isDraft = "DRAFT".equals(status);
        return new Summary(
                (UUID) rs.getObject("id"),
                (UUID) rs.getObject("logical_set_id"),
                (UUID) rs.getObject("source_version_id"),
                rs.getString("code"),
                rs.getString("title"),
                rs.getString("license_class"),
                rs.getString("bank_version"),
                rs.getInt("version_number"),
                rs.getInt("total_questions"),
                rs.getInt("duration_minutes"),
                rs.getInt("display_order"),
                status,
                1L,
                isDraft && !hasMissing ? "VALID" : (hasMissing ? "NEEDS_REPLACEMENT" : status),
                rs.getTimestamp("updated_at").toInstant(),
                isDraft && !hasMissing,
                hasMissing,
                isActive
        );
    };
}
