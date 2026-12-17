package com.dts.practice.adminpresets;

import com.dts.practice.adminpresets.AdminPresetModels.ChapterPickItem;
import com.dts.practice.adminpresets.AdminPresetModels.Create;
import com.dts.practice.adminpresets.AdminPresetModels.PickRandomRequest;
import com.dts.practice.adminpresets.AdminPresetModels.PresetQuestionItem;
import com.dts.practice.exception.BusinessException;
import com.dts.practice.service.CurrentQuestionBank;
import com.dts.practice.service.ExamMatrix;
import com.dts.practice.service.PresetExamSetValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Isolated PostgreSQL container only: never uses the application's configured DB. */
@Testcontainers(disabledWithoutDocker = true)
class AdminPresetStandardMatrixPostgresTest {
    @Container
    static final PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine");
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AdminPresetService service;
    private int nextId;
    private final UUID actor = UUID.randomUUID();

    @BeforeEach void setup() {
        var ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        service = new AdminPresetService(jdbc, mock(PresetExamSetValidator.class));
        nextId = 1;
        jdbc.execute("DROP TABLE IF EXISTS preset_exam_set_questions, preset_exam_sets, questions");
        jdbc.execute("""
            CREATE TABLE preset_exam_sets (
                id UUID PRIMARY KEY, logical_set_id UUID NOT NULL, source_version_id UUID,
                version_number INT NOT NULL, code TEXT NOT NULL, title TEXT NOT NULL,
                license_class TEXT NOT NULL, bank_version TEXT NOT NULL,
                total_questions INT NOT NULL, duration_minutes INT NOT NULL,
                display_order INT NOT NULL, status TEXT NOT NULL, is_active BOOLEAN NOT NULL,
                has_missing_questions BOOLEAN NOT NULL, updated_at TIMESTAMPTZ DEFAULT NOW()
            )
            """);
        jdbc.execute("""
            CREATE TABLE questions (
                id INT PRIMARY KEY, source_question_id INT NOT NULL, chapter INT NOT NULL,
                content_builder_chapter_id UUID, chapter_title TEXT, question_text TEXT DEFAULT 'sample',
                options JSONB DEFAULT '[]', correct_answer TEXT DEFAULT 'A', explanation TEXT,
                image_url TEXT, is_active BOOLEAN NOT NULL, replaced_by_question_id INT,
                is_critical BOOLEAN NOT NULL, critical_licenses JSONB, applicable_licenses JSONB,
                bank_version TEXT NOT NULL, deleted_at TIMESTAMPTZ
            )
            """);
        jdbc.execute("""
            CREATE TABLE preset_exam_set_questions (
                preset_exam_set_id UUID REFERENCES preset_exam_sets(id), question_order INT,
                question_id INT REFERENCES questions(id), PRIMARY KEY(preset_exam_set_id, question_order)
            )
            """);
    }

    private int add(String license, int chapter, boolean critical, boolean active) {
        int id = nextId++;
        String licenses = "[\"" + license + "\"]";
        jdbc.update("""
            INSERT INTO questions(id,source_question_id,chapter,is_active,is_critical,
                critical_licenses,applicable_licenses,bank_version)
            VALUES (?,?,?,?,?,CAST(? AS jsonb),CAST(? AS jsonb),?)
            """, id, id, chapter, active, critical, critical ? licenses : "[]", licenses,
                CurrentQuestionBank.DEFAULT_VERSION);
        return id;
    }

    private UUID draft(String license) {
        return tx.execute(s -> service.create(new Create("STD", "Draft", license, 1, 5), actor)).metadata().id();
    }

    private void supply(String license, boolean missingLast) {
        add(license, 1, true, true);
        var rule = ExamMatrix.forClass(license);
        rule.ordinaryByChapter().forEach((key, count) -> {
            List<Integer> chapters = rule.chaptersFor(key);
            int chapter = chapters.getLast(); // B1 has only chapter IV in the pooled III/IV group
            for (int i = 0; i < count - (missingLast && key == 6 ? 1 : 0); i++) {
                add(license, chapter, false, true);
            }
            add(license, chapter, false, false); // inactive must not satisfy a quota
            add("C", chapter, false, true);      // other license must not satisfy a quota
        });
    }

    @Test void standardB1SelectsChapterIVAndExactlyOneCritical() {
        supply("B1", false);
        UUID id = draft("B1");
        var result = tx.execute(s -> service.pickRandom(id,
                new PickRandomRequest(List.of(), true, null, true), actor));
        assertEquals(25, result.metadata().totalQuestions());
        assertEquals(19, result.metadata().durationMinutes());
        assertEquals(1, result.questionItems().stream().filter(PresetQuestionItem::criticalForLicense).count());
        Map<Integer, Long> counts = result.questionItems().stream()
                .filter(q -> !q.criticalForLicense())
                .collect(Collectors.groupingBy(PresetQuestionItem::chapter, Collectors.counting()));
        assertEquals(Map.of(1,8L,2,1L,4,1L,5,8L,6,6L), counts);
        assertEquals(25, result.sourceQuestionIds().stream().distinct().count());
    }

    @Test void standardBUsesCorrectedNineNineQuotas() {
        supply("B", false);
        var result = tx.execute(s -> service.pickRandom(draft("B"),
                new PickRandomRequest(null, true, 20, true), actor));
        assertEquals(30, result.metadata().totalQuestions());
        assertEquals(20, result.metadata().durationMinutes());
        Map<Integer, Long> counts = result.questionItems().stream()
                .filter(q -> !q.criticalForLicense())
                .collect(Collectors.groupingBy(PresetQuestionItem::chapter, Collectors.counting()));
        assertEquals(Map.of(1,8L,2,1L,3,1L,4,1L,5,9L,6,9L), counts);
        assertEquals(1, result.questionItems().stream().filter(PresetQuestionItem::criticalForLicense).count());
    }

    @Test void shortageLeavesOriginalDraftUntouched() {
        supply("B1", true);
        UUID id = draft("B1");
        int existing = add("B1", 7, false, true);
        jdbc.update("INSERT INTO preset_exam_set_questions VALUES (?,?,?)", id, 1, existing);
        jdbc.update("UPDATE preset_exam_sets SET total_questions=1 WHERE id=?", id);
        assertThrows(BusinessException.class, () -> tx.execute(s -> service.pickRandom(id,
                new PickRandomRequest(List.of(), true, null, true), actor)));
        var detail = service.detail(id);
        assertEquals(List.of(existing), detail.sourceQuestionIds());
        assertEquals(5, detail.metadata().durationMinutes());
        assertEquals(1, detail.metadata().totalQuestions());
    }

    @Test void customSelectionStillSupportsNonstandardChapterAndDuration() {
        add("A1", 7, false, true);
        add("A1", 7, false, true);
        UUID id = draft("A1");
        var result = tx.execute(s -> service.pickRandom(id,
                new PickRandomRequest(List.of(new ChapterPickItem(null, 7, 2, false)), true, 9), actor));
        assertEquals(2, result.metadata().totalQuestions());
        assertEquals(9, result.metadata().durationMinutes());
        assertTrue(result.questionItems().stream().allMatch(q -> q.chapter() == 7));
        assertTrue(result.questionItems().stream().noneMatch(PresetQuestionItem::criticalForLicense));
    }
}
