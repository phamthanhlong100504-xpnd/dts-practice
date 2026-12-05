package com.dts.practice.learning;

import com.dts.practice.entity.Exam;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

@Repository
@ConditionalOnProperty(name = "practice.learning-events.enabled", havingValue = "true")
public class LearningEventOutbox {
    private final JdbcTemplate jdbc;

    public LearningEventOutbox(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(Exam exam, TheoryExamLearningEvent event) {
        enqueue(event.id(),event.resultKey(),exam.getUserId(),exam.getId(),"THEORY_EXAM",
                exam.getCompletedAt(),event.payload(),"ADAPTIVE".equals(exam.getMode()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(UUID id, String key, UUID user, UUID session, String sourceType,
                        java.time.Instant completed, java.util.Map<String,Object> payload) {
        enqueue(id,key,user,session,sourceType,completed,payload,false);
    }

    private void enqueue(UUID id, String key, UUID user, UUID session, String sourceType,
                         java.time.Instant completed, java.util.Map<String,Object> payload, boolean verifyReplay) {
        String payloadJson=LearningEventCodec.encode(payload);
        int inserted=jdbc.update("""
                INSERT INTO learning_event_outbox
                    (event_id,result_key,user_id,source_session_id,source_type,event_type,
                     schema_version,occurred_at,payload)
                VALUES (?,?,?,?,?,'RESULT_FINALIZED',2,?,CAST(? AS jsonb))
                ON CONFLICT (event_id) DO NOTHING
                """, id, key, user, session, sourceType,
                completed.atOffset(ZoneOffset.UTC),payloadJson);
        if (inserted==0 && verifyReplay) {
            Boolean same=jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM learning_event_outbox WHERE event_id=? AND source_session_id=?
                        AND user_id=? AND payload=?::jsonb)
                    """,Boolean.class,id,session,user,payloadJson);
            if (!Boolean.TRUE.equals(same)) throw new IllegalStateException("ADAPTIVE_FINALIZATION_CONFLICT");
        }
    }

    @Transactional
    public List<Claim> claimOne() {
        return jdbc.query("""
                WITH next AS (
                    SELECT event_sequence FROM learning_event_outbox
                    WHERE published_at IS NULL AND next_attempt_at<=now()
                      AND (learning_lease_until IS NULL OR learning_lease_until<=now())
                    ORDER BY next_attempt_at,event_sequence LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE learning_event_outbox o
                SET learning_claim_token=?, learning_lease_until=now()+interval '60 seconds',
                    attempts=o.attempts+1
                FROM next WHERE o.event_sequence=next.event_sequence
                RETURNING o.event_sequence,o.user_id,o.payload::text,o.learning_claim_token,o.attempts
                """, (row, index) -> new Claim(row.getLong("event_sequence"),
                row.getObject("user_id", UUID.class), row.getString("payload"),
                row.getObject("learning_claim_token", UUID.class), row.getInt("attempts")), UUID.randomUUID());
    }

    @Transactional
    public boolean published(Claim claim) {
        return jdbc.update("""
                UPDATE learning_event_outbox
                SET published_at=now(),last_error=NULL,learning_claim_token=NULL,learning_lease_until=NULL
                WHERE event_sequence=? AND learning_claim_token=?
                  AND learning_lease_until>now() AND published_at IS NULL
                """, claim.sequence(), claim.token()) == 1;
    }

    @Transactional
    public boolean retry(Claim claim, String reason) {
        int backoff = Math.min(300, 1 << Math.min(claim.attempts(), 9));
        return jdbc.update("""
                UPDATE learning_event_outbox
                SET last_error=?, next_attempt_at=now()+(? * interval '1 second'),
                    learning_claim_token=NULL, learning_lease_until=NULL
                WHERE event_sequence=? AND learning_claim_token=?
                  AND learning_lease_until>now() AND published_at IS NULL
                """, reason, backoff, claim.sequence(), claim.token()) == 1;
    }

    public record Claim(long sequence, UUID userId, String payload, UUID token, int attempts) {}
}
