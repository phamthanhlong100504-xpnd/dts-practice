package com.dts.practice.repository;

import com.dts.practice.entity.PresetExamSet;
import com.dts.practice.enums.PresetExamSetStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface PresetExamSetRepository
        extends JpaRepository<PresetExamSet, UUID> {

    // Resolve by logical identity even if the attempted version has been archived.
    // A shared lock on the live version serializes with an admin deactivation.
    @Query(value = """
            SELECT p.* FROM preset_exam_sets original
            JOIN admin_preset_active_versions a ON a.logical_set_id = original.logical_set_id
            JOIN preset_exam_sets p ON p.logical_set_id = a.logical_set_id AND p.id = a.active_version_id
            WHERE original.id = :sourceId AND original.license_class = :license
              AND original.bank_version = :bank
              AND p.license_class = :license AND p.bank_version = :bank
              AND p.status = 'PUBLISHED' AND p.is_active = TRUE
            FOR SHARE OF p
            """, nativeQuery = true)
    List<PresetExamSet> lockPublishedRetryVersions(@Param("sourceId") UUID sourceId,
            @Param("license") String license, @Param("bank") String bank);

    default List<PresetExamSet> findByLicenseClassAndBankVersionAndStatusOrderByDisplayOrderAscCodeAsc(
            String licenseClass, String bankVersion, PresetExamSetStatus status) {
        return findActivePublishedVersions(licenseClass, status.name());
    }

    @Query(value = "SELECT p.* FROM preset_exam_sets p " +
            "JOIN admin_preset_active_versions a ON a.logical_set_id=p.logical_set_id " +
            "AND a.active_version_id=p.id " +
            "WHERE p.license_class=:licenseClass " +
            "AND p.status=:status ORDER BY p.display_order ASC,p.code ASC", nativeQuery=true)
    List<PresetExamSet>
    findActivePublishedVersions(
            @Param("licenseClass") String licenseClass,
            @Param("status") String status
    );

    List<PresetExamSet> findByLogicalSetIdIn(java.util.Collection<UUID> logicalSetIds);

    List<PresetExamSet> findByLogicalSetIdOrderByVersionNumberDesc(UUID logicalSetId);

    List<PresetExamSet> findByHasMissingQuestionsTrueOrderByUpdatedAtDesc();
}