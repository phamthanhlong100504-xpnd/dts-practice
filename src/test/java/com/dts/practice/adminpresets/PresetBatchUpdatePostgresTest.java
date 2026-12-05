package com.dts.practice.adminpresets;

import com.dts.practice.exception.BusinessException;
import com.dts.practice.service.PresetExamSetValidator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static com.dts.practice.adminpresets.PresetBatchUpdateQueue.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Testcontainers
class PresetBatchUpdatePostgresTest {
    @Container static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");
    private static JdbcTemplate db;
    private static DataSourceTransactionManager transactions;

    private final UUID admin = UUID.randomUUID();
    private PresetExamSetValidator validator;
    private PresetPublicationService publication;
    private PresetBatchUpdateQueue queue;

    @BeforeAll
    static void schema() {
        var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        db = new JdbcTemplate(source);
        transactions = new DataSourceTransactionManager(source);
        db.execute("""
            CREATE TABLE questions (
                id INTEGER PRIMARY KEY, source_question_id INTEGER NOT NULL, question_text TEXT NOT NULL,
                chapter INTEGER NOT NULL DEFAULT 1, is_active BOOLEAN NOT NULL, replaced_by_question_id INTEGER,
                bank_version TEXT NOT NULL DEFAULT 'bank-fixture', applicable_licenses JSONB NOT NULL DEFAULT '["B"]',
                deleted_at TIMESTAMPTZ
            );
            CREATE TABLE preset_exam_sets (
                id UUID PRIMARY KEY, logical_set_id UUID NOT NULL, source_version_id UUID REFERENCES preset_exam_sets(id),
                version_number INTEGER NOT NULL, code VARCHAR(32) NOT NULL, title VARCHAR(200) NOT NULL,
                license_class VARCHAR(10) NOT NULL, bank_version VARCHAR(64) NOT NULL, total_questions INTEGER NOT NULL,
                duration_minutes INTEGER NOT NULL, display_order INTEGER NOT NULL, status VARCHAR(20) NOT NULL,
                is_active BOOLEAN NOT NULL, has_missing_questions BOOLEAN NOT NULL, updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                UNIQUE (logical_set_id, version_number)
            );
            CREATE UNIQUE INDEX one_live_preset ON preset_exam_sets(logical_set_id) WHERE is_active;
            CREATE TABLE preset_exam_set_questions (
                preset_exam_set_id UUID REFERENCES preset_exam_sets(id), question_order INTEGER,
                question_id INTEGER NOT NULL REFERENCES questions(id), PRIMARY KEY(preset_exam_set_id, question_order)
            );
            CREATE TABLE exams (
                id UUID PRIMARY KEY, preset_exam_set_id UUID REFERENCES preset_exam_sets(id), score INTEGER NOT NULL
            );
            """);
    }

    @BeforeEach
    void setup() {
        db.execute("TRUNCATE exams, preset_exam_set_questions, preset_exam_sets, questions");
        db.update("""
            INSERT INTO questions(id, source_question_id, question_text, is_active, replaced_by_question_id)
            VALUES (1, 1, 'Câu cũ', FALSE, 2), (2, 1, 'Câu trung gian', FALSE, 3), (3, 1, 'Câu mới', TRUE, NULL),
                   (4, 2, 'Câu bị gỡ', FALSE, NULL), (5, 3, 'Câu vẫn dùng', TRUE, NULL)
            """);
        validator = mock(PresetExamSetValidator.class);
        var proxy = new ProxyFactory(new PresetPublicationService(db, validator));
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(transactions);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        proxy.addAdvice(interceptor);
        publication = (PresetPublicationService) proxy.getProxy();
        queue = new PresetBatchUpdateQueue(publication);
    }

    @ParameterizedTest @ValueSource(ints = {26, 100})
    void oneCommandRunsAllEligiblePresetsInBatchesOfAtMostFifteen(int size) {
        for (int i = 0; i < size; i++) create("READY-" + i, "PUBLISHED", 1);
        UUID draft = create("DRAFT", "DRAFT", 1);
        UUID deleted = create("DELETED", "PUBLISHED", 4);
        UUID wrongLicense = create("WRONG-LICENSE", "PUBLISHED", 1);
        db.update("UPDATE preset_exam_sets SET license_class='A1' WHERE id=?", wrongLicense);

        var started = queue.start(admin);
        assertEquals(size, started.items().size());
        assertEquals(started.id(), queue.start(UUID.randomUUID()).id());
        for (int processed = 0; processed < size;) {
            queue.runBatch();
            processed = Math.min(size, processed + 15);
            assertEquals(processed, queue.current().items().stream().filter(item -> item.outcome() == UPDATED).count());
            assertEquals(processed < size, queue.current().running());
        }
        assertEquals(size, db.queryForObject("SELECT count(*) FROM preset_exam_sets WHERE version_number=2", Integer.class));
        assertEquals("DRAFT", status(draft));
        assertEquals("PUBLISHED", status(deleted));
        assertEquals("PUBLISHED", status(wrongLicense));
        assertThrows(BusinessException.class, () -> queue.start(admin));
        assertEquals(started.id(), queue.current().id());
    }

    @Test
    void manualUpdateAndFailuresDoNotDuplicateOrArchiveTheWrongVersion() {
        UUID success = create("SUCCESS", "PUBLISHED", 1);
        UUID manual = create("MANUAL", "PUBLISHED", 1);
        UUID validationFailure = create("INVALID", "PUBLISHED", 1);
        db.update("INSERT INTO questions(id,source_question_id,question_text,is_active,replaced_by_question_id) "
                + "VALUES (6,6,'Câu cũ',FALSE,7),(7,6,'Câu thay thế',TRUE,NULL)");
        UUID withdrawn = create("WITHDRAWN", "PUBLISHED", 6);
        UUID history = UUID.randomUUID();
        db.update("INSERT INTO exams VALUES (?,?,27)", history, success);

        queue.start(admin);
        publication.resolveAffectedPreset(manual, suggested(), admin);
        db.update("UPDATE questions SET is_active=FALSE WHERE id=7");
        doAnswer(invocation -> {
            assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            if ("INVALID".equals(invocation.<com.dts.practice.entity.PresetExamSet>getArgument(0).getCode())) {
                throw BusinessException.conflict("Không đạt cấu hình đề.");
            }
            return null;
        }).when(validator).validateDraft(any(), anyList());

        queue.runBatch();
        var outcomes = queue.current().items();
        assertEquals(UPDATED, item(outcomes, success).outcome());
        assertEquals(SKIPPED, item(outcomes, manual).outcome());
        assertEquals(FAILED, item(outcomes, validationFailure).outcome());
        assertEquals(FAILED, item(outcomes, withdrawn).outcome());
        assertEquals("Không đạt cấu hình đề.", item(outcomes, validationFailure).message());
        assertEquals("PUBLISHED", status(validationFailure));
        assertEquals("PUBLISHED", status(withdrawn));
        assertEquals(1, versions(manual));
        assertEquals(0, versions(validationFailure));
        assertEquals(0, versions(withdrawn));
        assertEquals("ARCHIVED", status(success));
        assertEquals(List.of(5, 3), questions(item(outcomes, success).newVersionId()));
        assertEquals(List.of(5, 1), questions(success));
        assertEquals(success, db.queryForObject("SELECT preset_exam_set_id FROM exams WHERE id=?", UUID.class, history));
        assertEquals(27, db.queryForObject("SELECT score FROM exams WHERE id=?", Integer.class, history));
        assertThrows(BusinessException.class, () -> publication.resolveAffectedPreset(success, suggested(), admin));
        assertEquals(1, versions(success));
    }

    @Test
    void concurrentCommandsShareOneJobAndRestartRediscoversOnlyTheRemainder() throws Exception {
        for (int i = 0; i < 26; i++) create("RESTART-" + i, "PUBLISHED", 1);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {release.await(); return queue.start(admin);});
            var second = pool.submit(() -> {release.await(); return queue.start(UUID.randomUUID());});
            release.countDown();
            assertEquals(first.get(10, TimeUnit.SECONDS).id(), second.get(10, TimeUnit.SECONDS).id());
        }
        queue.runBatch();
        var restarted = new PresetBatchUpdateQueue(publication);
        assertNull(restarted.current().id());
        assertEquals(11, restarted.start(admin).items().size());
        restarted.runBatch();
        assertFalse(restarted.current().running());
        assertEquals(26, db.queryForObject("SELECT count(*) FROM preset_exam_sets WHERE version_number=2", Integer.class));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM preset_exam_sets WHERE version_number>2", Integer.class));
    }

    private UUID create(String code, String status, int inactiveQuestion) {
        UUID id = UUID.randomUUID();
        db.update("""
            INSERT INTO preset_exam_sets(id,logical_set_id,version_number,code,title,license_class,bank_version,
                total_questions,duration_minutes,display_order,status,is_active,has_missing_questions)
            VALUES (?,?,1,?,?,'B','bank-fixture',2,19,1,?,?,TRUE)
            """, id, id, code, code, status, "PUBLISHED".equals(status));
        db.update("INSERT INTO preset_exam_set_questions VALUES (?,1,5),(?,2,?)", id, id, inactiveQuestion);
        return id;
    }

    private String status(UUID id) {
        return db.queryForObject("SELECT status FROM preset_exam_sets WHERE id=?", String.class, id);
    }

    private int versions(UUID sourceId) {
        return db.queryForObject("SELECT count(*) FROM preset_exam_sets WHERE source_version_id=?", Integer.class, sourceId);
    }

    private List<Integer> questions(UUID id) {
        return db.queryForList("SELECT question_id FROM preset_exam_set_questions WHERE preset_exam_set_id=? ORDER BY question_order",
                Integer.class, id);
    }

    private static PresetBatchUpdateQueue.Item item(List<PresetBatchUpdateQueue.Item> items, UUID id) {
        return items.stream().filter(item -> item.presetId().equals(id)).findFirst().orElseThrow();
    }

    private static PresetPublicationService.ResolvePresetRequest suggested() {
        return new PresetPublicationService.ResolvePresetRequest("REPLACE_AND_PUBLISH", Map.of(), true, false);
    }
}
