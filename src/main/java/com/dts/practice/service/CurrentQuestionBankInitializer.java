package com.dts.practice.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Loads the newest active theory bank_version from dts_practice.questions on application startup
 * so CurrentQuestionBank stays aligned without hardcoded redeploys when CSV imports publish a new bank_version.
 */
@Component
@Slf4j
public class CurrentQuestionBankInitializer implements SmartInitializingSingleton {

    private final JdbcTemplate jdbcTemplate;

    public CurrentQuestionBankInitializer(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void afterSingletonsInstantiated() {
        try {
            List<String> versions = jdbcTemplate.query(
                    "SELECT bank_version FROM questions "
                            + "WHERE is_active = TRUE AND deleted_at IS NULL AND bank_version <> 'legacy-v1' "
                            + "GROUP BY bank_version "
                            + "ORDER BY CASE WHEN COUNT(*) >= 250 THEN 0 ELSE 1 END ASC, "
                            + "CASE WHEN bank_version = '" + CurrentQuestionBank.DEFAULT_VERSION + "' THEN 0 ELSE 1 END ASC, "
                            + "MAX(updated_at) DESC LIMIT 1",
                    (rs, rowNum) -> rs.getString(1)
            );
            if (!versions.isEmpty() && versions.getFirst() != null && !versions.getFirst().isBlank()) {
                CurrentQuestionBank.setCurrentVersion(versions.getFirst());
                log.info("Initialized CurrentQuestionBank to active version '{}'", CurrentQuestionBank.currentVersion());
            }
        } catch (Exception ex) {
            log.warn("Could not load active bank_version on startup, keeping '{}': {}",
                    CurrentQuestionBank.currentVersion(), ex.getMessage());
        }
    }
}
