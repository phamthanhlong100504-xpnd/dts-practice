package com.dts.practice.adminpresets;

import com.dts.practice.adminpresets.AdminPresetModels.Create;
import com.dts.practice.service.PresetExamSetValidator;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.mock;

@Testcontainers
class AdminPresetCreationPostgresTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test
    void defaultsPutNewLogicalSetsFirstBeforePaginationAcrossLicenses() {
        var dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE preset_exam_sets (
                    id UUID PRIMARY KEY, logical_set_id UUID NOT NULL, source_version_id UUID,
                    version_number INTEGER NOT NULL, code VARCHAR(32) NOT NULL, title VARCHAR(200) NOT NULL,
                    license_class VARCHAR(10) NOT NULL, bank_version VARCHAR(64) NOT NULL,
                    total_questions INTEGER NOT NULL, duration_minutes INTEGER NOT NULL,
                    display_order INTEGER NOT NULL CHECK (display_order > 0), status VARCHAR(20) NOT NULL,
                    is_active BOOLEAN NOT NULL, has_missing_questions BOOLEAN NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(), updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                    UNIQUE (logical_set_id, version_number), UNIQUE (license_class, bank_version, code, version_number)
                )
                """);
        jdbc.execute("""
                CREATE TABLE questions (
                    id INTEGER PRIMARY KEY, source_question_id INTEGER, chapter INTEGER, content_builder_chapter_id UUID,
                    chapter_title TEXT, question_text TEXT, options JSONB, correct_answer TEXT, explanation TEXT,
                    image_url TEXT, is_active BOOLEAN, replaced_by_question_id INTEGER, is_critical BOOLEAN, critical_licenses JSONB
                )
                """);
        jdbc.execute("""
                CREATE TABLE preset_exam_set_questions (
                    preset_exam_set_id UUID NOT NULL REFERENCES preset_exam_sets(id),
                    question_order INTEGER NOT NULL, question_id INTEGER NOT NULL REFERENCES questions(id)
                )
                """);
        var service = new AdminPresetService(jdbc, mock(PresetExamSetValidator.class));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var actor = UUID.randomUUID();

        var older = tx.execute(status -> service.create(new Create(null, "Bộ đề luyện tập", "A1", null), actor))
                .metadata();
        jdbc.update("""
                UPDATE preset_exam_sets
                SET created_at = '2000-01-01T00:00:00Z', status = 'PUBLISHED', has_missing_questions = TRUE
                WHERE id = ?
                """, older.id());
        var newest = tx.execute(status -> service.create(new Create(null, "Bộ đề luyện tập", "B", null), actor))
                .metadata();
        var legacy = tx.execute(status -> service.create(new Create("MANUAL", "Bộ đề đặt thứ tự", "B", 5), actor))
                .metadata();
        var clone = tx.execute(status -> service.cloneVersion(older.id(), actor)).metadata();
        jdbc.update("UPDATE preset_exam_sets SET created_at = '2100-01-01T00:00:00Z' WHERE id = ?", clone.id());

        assertEquals(older.logicalSetId().toString().replace("-", ""), older.code());
        assertEquals(newest.logicalSetId().toString().replace("-", ""), newest.code());
        assertNotEquals(older.code(), newest.code());
        assertEquals(1, older.displayOrder());
        assertEquals(1, newest.displayOrder());
        assertEquals("MANUAL", legacy.code());
        assertEquals(5, legacy.displayOrder());
        assertEquals(newest.id(), service.list(null, null, null, null, 1, 0).items().getFirst().id());
        assertEquals(clone.id(), service.list(null, null, null, null, 1, 1).items().getFirst().id());
        assertEquals(legacy.id(), service.list(null, null, null, null, 1, 2).items().getFirst().id());
        assertEquals(clone.id(), service.list("A1", null, null, null, 1, 0).items().getFirst().id());
    }
}
