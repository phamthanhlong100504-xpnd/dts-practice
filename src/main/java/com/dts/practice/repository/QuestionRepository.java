package com.dts.practice.repository;

import com.dts.practice.entity.Question;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface QuestionRepository extends JpaRepository<Question, Integer> {

    @Query("SELECT CASE WHEN COUNT(q) > 0 THEN true ELSE false END FROM Question q WHERE q.bankVersion = :bankVersion AND q.mediaFileId = :mediaFileId AND q.isActive = true")
    boolean existsByBankVersionAndMediaFileId(@Param("bankVersion") String bankVersion, @Param("mediaFileId") java.util.UUID mediaFileId);

    Optional<Question> findByContentBuilderQuestionId(java.util.UUID contentBuilderQuestionId);

    @Query("SELECT q FROM Question q WHERE q.bankVersion = :bankVersion AND q.sourceQuestionId = :sourceQuestionId AND q.isActive = true")
    Optional<Question> findByBankVersionAndSourceQuestionId(
            @Param("bankVersion") String bankVersion,
            @Param("sourceQuestionId") Integer sourceQuestionId
    );

    List<Question> findByBankVersion(String bankVersion);

    @Query("SELECT COALESCE(MAX(q.sourceQuestionId), 0) FROM Question q WHERE q.bankVersion = :bankVersion")
    Integer findMaxSourceQuestionId(@Param("bankVersion") String bankVersion);


    // Giữ các truy vấn cũ để không ảnh hưởng những nơi còn sử dụng chúng.
    @Query("SELECT q FROM Question q WHERE q.chapter = :chapter AND q.isActive = true")
    List<Question> findByChapter(@Param("chapter") Integer chapter);

    @Query("SELECT q FROM Question q WHERE q.isCritical = true AND q.isActive = true")
    List<Question> findByIsCriticalTrue();

    @Query(
        value = "SELECT * FROM questions "
              + "WHERE is_critical = TRUE AND is_active = TRUE ORDER BY RANDOM() LIMIT :limit",
        nativeQuery = true
    )
    List<Question> findRandomCriticalQuestions(@Param("limit") int limit);

    @Query(
        value = "SELECT * FROM questions "
              + "WHERE chapter = :chapter AND is_critical = FALSE AND is_active = TRUE "
              + "ORDER BY RANDOM() LIMIT :limit",
        nativeQuery = true
    )
    List<Question> findRandomNonCriticalByChapter(
            @Param("chapter") Integer chapter,
            @Param("limit") int limit
    );

    @Query(
        value = "SELECT * FROM questions "
              + "WHERE is_critical = FALSE AND is_active = TRUE ORDER BY RANDOM() LIMIT :limit",
        nativeQuery = true
    )
    List<Question> findRandomNonCritical(@Param("limit") int limit);

    @Query("SELECT COUNT(q) FROM Question q WHERE q.chapter = :chapter AND q.isActive = true")
    long countByChapter(@Param("chapter") Integer chapter);

    @Query("SELECT COUNT(q) FROM Question q WHERE q.isCritical = true AND q.isActive = true")
    long countByIsCriticalTrue();

    @Query("SELECT q FROM Question q WHERE q.bankVersion = :bankVersion AND q.chapter = :chapter AND q.isActive = true ORDER BY q.sourceQuestionId ASC")
    List<Question> findByBankVersionAndChapterOrderBySourceQuestionIdAsc(
            @Param("bankVersion") String bankVersion,
            @Param("chapter") Integer chapter
    );

    @Query("SELECT q FROM Question q WHERE q.bankVersion = :bankVersion AND q.isCritical = true AND q.isActive = true ORDER BY q.sourceQuestionId ASC")
    List<Question> findByBankVersionAndIsCriticalTrueOrderBySourceQuestionIdAsc(
            @Param("bankVersion") String bankVersion
    );

    @Query("SELECT COUNT(q) FROM Question q WHERE q.bankVersion = :bankVersion AND q.isActive = true")
    long countByBankVersion(@Param("bankVersion") String bankVersion);

    @Query("SELECT COUNT(q) FROM Question q WHERE q.bankVersion = :bankVersion AND q.chapter = :chapter AND q.isActive = true")
    long countByBankVersionAndChapter(
            @Param("bankVersion") String bankVersion,
            @Param("chapter") Integer chapter
    );

    @Query(
        value = "SELECT * FROM questions "
              + "WHERE bank_version = :bankVersion "
              + "AND is_active = TRUE "
              + "AND chapter = :chapter "
              + "AND jsonb_exists(applicable_licenses, :licenseClass) "
              + "ORDER BY source_question_id",
        nativeQuery = true
    )
    List<Question> findByBankVersionAndChapterAndLicenseClass(
            @Param("bankVersion") String bankVersion,
            @Param("chapter") Integer chapter,
            @Param("licenseClass") String licenseClass
    );

    @Query(
        value = "SELECT * FROM questions "
              + "WHERE bank_version = :bankVersion "
              + "AND is_active = TRUE "
              + "AND is_critical = TRUE "
              + "AND jsonb_exists(critical_licenses, :licenseClass) "
              + "ORDER BY source_question_id",
        nativeQuery = true
    )
    List<Question> findCriticalByBankVersionAndLicenseClass(
            @Param("bankVersion") String bankVersion,
            @Param("licenseClass") String licenseClass
    );

    // Không có dòng kết quả nếu câu không thuộc bộ hiện hành hoặc hạng đã chọn.
    // Có dòng kết quả với giá trị false nếu câu thuộc hạng nhưng không phải điểm liệt.
    @Query(
        value = "SELECT COALESCE("
              + "q.is_critical AND jsonb_exists(q.critical_licenses, :licenseClass), "
              + "FALSE) "
              + "FROM questions q "
              + "WHERE q.id = :questionId "
              + "AND q.bank_version = :bankVersion "
              + "AND q.is_active = TRUE "
              + "AND jsonb_exists(q.applicable_licenses, :licenseClass)",
        nativeQuery = true
    )
    Optional<Boolean> findCriticalFlagForLicense(
            @Param("questionId") Integer questionId,
            @Param("bankVersion") String bankVersion,
            @Param("licenseClass") String licenseClass
    );

    @Query(
        value = "SELECT COUNT(*) FROM questions "
              + "WHERE bank_version = :bankVersion "
              + "AND is_active = TRUE "
              + "AND jsonb_exists(applicable_licenses, :licenseClass)",
        nativeQuery = true
    )
    long countByBankVersionAndLicenseClass(
            @Param("bankVersion") String bankVersion,
            @Param("licenseClass") String licenseClass
    );

    @Query(
        value = "SELECT COUNT(*) FROM questions "
              + "WHERE bank_version = :bankVersion "
              + "AND is_active = TRUE "
              + "AND chapter = :chapter "
              + "AND jsonb_exists(applicable_licenses, :licenseClass)",
        nativeQuery = true
    )
    long countByBankVersionAndChapterAndLicenseClass(
            @Param("bankVersion") String bankVersion,
            @Param("chapter") Integer chapter,
            @Param("licenseClass") String licenseClass
    );

    @Query(
        value = "SELECT * FROM questions "
            + "WHERE bank_version = :bankVersion "
            + "AND is_active = TRUE "
            + "AND deleted_at IS NULL "
            + "AND jsonb_exists(applicable_licenses, :licenseClass) "
            + "AND is_critical = TRUE "
            + "AND jsonb_exists(critical_licenses, :licenseClass) "
            + "ORDER BY RANDOM() LIMIT 1",
        nativeQuery = true
    )
    List<Question> findRandomExamCritical(
            @Param("bankVersion") String bankVersion,
            @Param("licenseClass") String licenseClass
    );

    @Query(
        value = "SELECT * FROM questions "
            + "WHERE bank_version = :bankVersion "
            + "AND is_active = TRUE "
            + "AND deleted_at IS NULL "
            + "AND chapter = :chapter "
            + "AND jsonb_exists(applicable_licenses, :licenseClass) "
            + "AND NOT jsonb_exists("
            + "COALESCE(critical_licenses, '[]'::jsonb), :licenseClass"
            + ") "
            + "ORDER BY RANDOM() LIMIT :limit",
        nativeQuery = true
    )
    List<Question> findRandomExamOrdinary(
            @Param("bankVersion") String bankVersion,
            @Param("licenseClass") String licenseClass,
            @Param("chapter") int chapter,
            @Param("limit") int limit
    );

    @Query(
        value = "SELECT * FROM questions "
            + "WHERE bank_version = :bankVersion "
            + "AND is_active = TRUE "
            + "AND deleted_at IS NULL "
            + "AND chapter IN (:chapters) "
            + "AND jsonb_exists(applicable_licenses, :licenseClass) "
            + "AND NOT jsonb_exists("
            + "COALESCE(critical_licenses, '[]'::jsonb), :licenseClass"
            + ") "
            + "ORDER BY RANDOM() LIMIT :limit",
        nativeQuery = true
    )
    List<Question> findRandomExamOrdinaryInChapters(
            @Param("bankVersion") String bankVersion,
            @Param("licenseClass") String licenseClass,
            @Param("chapters") List<Integer> chapters,
            @Param("limit") int limit
    );
}