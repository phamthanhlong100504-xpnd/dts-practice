package com.dts.practice.service;

import com.dts.practice.dto.response.LearningBankCatalogResponse;
import com.dts.practice.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class LearningBankCatalogService {

    private final JdbcTemplate jdbcTemplate;

    public LearningBankCatalogResponse get(String licenseClass) {
        if (licenseClass == null || licenseClass.isBlank()) {
            throw BusinessException.badRequest("License class is required");
        }

        String license = licenseClass.trim().toUpperCase(Locale.ROOT);
        ExamMatrix.forClass(license);
        String bank = CurrentQuestionBank.currentVersion();

        List<LearningBankCatalogResponse.Chapter> chapters =
                jdbcTemplate.query("""
                        SELECT q.chapter AS chapter_id,
                               COALESCE(
                                   MAX(NULLIF(BTRIM(q.chapter_title), '')),
                                   CASE q.chapter
                                       WHEN 1 THEN 'Quy định chung và quy tắc giao thông đường bộ'
                                       WHEN 2 THEN 'Văn hóa giao thông, đạo đức người lái xe, kỹ năng PCCC và cứu hộ, cứu nạn'
                                       WHEN 3 THEN 'Kỹ thuật lái xe'
                                       WHEN 4 THEN 'Cấu tạo và sửa chữa'
                                       WHEN 5 THEN 'Báo hiệu đường bộ'
                                       WHEN 6 THEN 'Giải thế sa hình và kỹ năng xử lý tình huống giao thông'
                                       ELSE 'Chương ' || q.chapter
                                   END
                               ) AS chapter_name,
                               COUNT(*)::integer AS total_questions,
                               COUNT(*) FILTER (
                                   WHERE q.is_critical
                                     AND jsonb_exists(q.critical_licenses, ?)
                               )::integer AS critical_questions
                        FROM questions q
                        WHERE q.bank_version = ?
                          AND q.is_active = TRUE
                          AND q.chapter > 0
                          AND jsonb_exists(q.applicable_licenses, ?)
                        GROUP BY q.chapter
                        ORDER BY q.chapter
                        """,
                        (rs, row) -> new LearningBankCatalogResponse.Chapter(
                                rs.getInt("chapter_id"),
                                rs.getString("chapter_name"),
                                rs.getInt("total_questions"),
                                rs.getInt("critical_questions")
                        ),
                        license, bank, license
                );

        if (chapters.stream().anyMatch(chapter ->
                chapter.chapterName() == null
                        || chapter.chapterName().isBlank())) {
            throw BusinessException.conflict(
                    "Missing chapter metadata for question bank " + bank
            );
        }

        int total = chapters.stream()
                .mapToInt(LearningBankCatalogResponse.Chapter::totalQuestions)
                .sum();

        int critical = chapters.stream()
                .mapToInt(LearningBankCatalogResponse.Chapter::criticalQuestions)
                .sum();

        if (total == 0) {
            throw BusinessException.conflict(
                    "Current question bank is empty for " + license
            );
        }

        return new LearningBankCatalogResponse(
                license,
                bank,
                total,
                critical,
                List.copyOf(chapters)
        );
    }
}