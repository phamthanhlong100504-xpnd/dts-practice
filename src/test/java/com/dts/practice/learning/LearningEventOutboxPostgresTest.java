package com.dts.practice.learning;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DTS_OUTBOX_TEST_DATABASE", matches = "dts_practice_outbox_test_[0-9a-f]{12}")
class LearningEventOutboxPostgresTest {
    @Test
    void rollbackReplayAndExpiredClaimAreFenced() throws Exception {
        var password = System.getenv("DTS_OUTBOX_TEST_PASSWORD");
        var user = System.getenv("DTS_OUTBOX_TEST_USER");
        assertNotNull(password);
        assertNotNull(user);
        var dataSource = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5433/"
                + System.getenv("DTS_OUTBOX_TEST_DATABASE") + "?connectTimeout=5", user, password);
        var jdbc = new JdbcTemplate(dataSource);
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        jdbc.execute(new ClassPathResource("db/migration/V50__create_learning_event_outbox.sql")
                .getContentAsString(StandardCharsets.UTF_8));

        var exam = TheoryExamLearningEventTest.exam();
        var event = TheoryExamLearningEvent.create(exam, TheoryExamLearningEventTest.answers(),
                TheoryExamLearningEventTest.JSON);
        var outbox = new LearningEventOutbox(jdbc);
        assertThrows(IllegalStateException.class, () -> transactions.executeWithoutResult(status -> {
            outbox.enqueue(exam, event);
            throw new IllegalStateException("source rollback");
        }));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM learning_event_outbox", Integer.class));

        transactions.executeWithoutResult(status -> {
            outbox.enqueue(exam, event);
            outbox.enqueue(exam, event);
        });
        var first = transactions.execute(status -> outbox.claimOne()).getFirst();
        assertTrue(transactions.execute(status -> outbox.claimOne()).isEmpty());
        jdbc.update("UPDATE learning_event_outbox SET learning_lease_until=now()-interval '1 second' WHERE event_sequence=?",
                first.sequence());
        var second = transactions.execute(status -> outbox.claimOne()).getFirst();
        assertNotEquals(first.token(), second.token());
        assertEquals(first.sequence(), second.sequence());
        assertEquals(first.payload(), second.payload());
        assertFalse(transactions.execute(status -> outbox.published(first)).booleanValue());
        assertFalse(transactions.execute(status -> outbox.retry(first, "STALE")).booleanValue());
        assertTrue(transactions.execute(status -> outbox.retry(second, "BROKER_UNAVAILABLE")).booleanValue());
        assertTrue(transactions.execute(status -> outbox.claimOne()).isEmpty());
        jdbc.update("UPDATE learning_event_outbox SET next_attempt_at=now() WHERE event_sequence=?", second.sequence());
        var third = transactions.execute(status -> outbox.claimOne()).getFirst();
        assertTrue(transactions.execute(status -> outbox.published(third)).booleanValue());
        assertTrue(transactions.execute(status -> outbox.claimOne()).isEmpty());
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM learning_event_outbox WHERE published_at IS NOT NULL
                """, Integer.class));
        System.out.println("PASS PostgreSQL Outbox: rollback, stable replay, lease and retry fencing");
    }
}
