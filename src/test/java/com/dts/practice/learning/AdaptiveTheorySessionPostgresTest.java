package com.dts.practice.learning;

import com.dts.practice.entity.Exam;
import com.dts.practice.entity.ExamAnswer;
import com.dts.practice.entity.Question;
import com.dts.practice.enums.ExamStatus;
import com.dts.practice.repository.QuestionRepository;
import com.dts.practice.service.CurrentQuestionBank;
import com.dts.practice.service.QuestionSnapshotHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="DTS_ADAPTIVE_TEST_DATABASE",matches="dts_practice_adaptive_test_[0-9a-f]{12}")
class AdaptiveTheorySessionPostgresTest {
    private final ObjectMapper json=new ObjectMapper();
    private final String bank=CurrentQuestionBank.currentVersion();

    @Test
    void createsOneFrozenAdaptiveSessionAndWritesOneSourceManifest() throws Exception {
        var data=new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5433/"
                +System.getenv("DTS_ADAPTIVE_TEST_DATABASE")+"?connectTimeout=5",
                System.getenv("DTS_ADAPTIVE_TEST_USER"),System.getenv("DTS_ADAPTIVE_TEST_PASSWORD"));
        var jdbc=new JdbcTemplate(data);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(data));
        for (String script : List.of("V1__init_practice_schema.sql","V3__add_time_limit_and_mode.sql",
                "V9__version_question_bank.sql","V11__version_exams_and_expand_license_classes.sql",
                "V14__one_active_exam_per_user_license.sql","V15__pause_exam_sessions.sql",
                "V50__create_learning_event_outbox.sql","V51__record_adaptive_theory_starts.sql")) {
            jdbc.execute(new ClassPathResource("db/migration/"+script).getContentAsString(StandardCharsets.UTF_8));
        }
        jdbc.execute("""
                ALTER TABLE public.questions ADD COLUMN is_active boolean NOT NULL DEFAULT true,
                    ADD COLUMN deleted_at timestamptz;
                ALTER TABLE public.exam_answers ADD COLUMN question_snapshot jsonb
                """);
        var first=question(1);
        var second=question(2);
        for (var q : List.of(first,second)) {
            jdbc.update("""
                    INSERT INTO public.questions(id,chapter,question_text,options,correct_answer,bank_version,
                        source_question_id,applicable_licenses,critical_licenses,content_builder_question_id)
                    VALUES (?,1,'Fixture',?::jsonb,'A',?,?, '["B"]'::jsonb,'[]'::jsonb,?)
                    """,q.getId(),q.getOptions(),bank,q.getSourceQuestionId(),q.getContentBuilderQuestionId());
        }
        var repo=mock(QuestionRepository.class);
        when(repo.findAllById(any())).thenReturn(List.of(first,second));
        var service=new AdaptiveTheorySessionService(jdbc,repo,json);
        UUID execution=UUID.randomUUID(), learner=UUID.randomUUID(), proposal=UUID.randomUUID();
        var items=List.of(item(1,second),item(2,first));
        var request=new AdaptiveTheorySessionService.Start(execution,proposal,learner,bank,"B","Asia/Ho_Chi_Minh",2,items);

        var bad=new AdaptiveTheorySessionService.Start(UUID.randomUUID(),proposal,learner,bank,"B","Asia/Ho_Chi_Minh",2,
                List.of(new AdaptiveTheorySessionService.Item(1,second.getContentBuilderQuestionId(),2,2,1,"0".repeat(64)),items.get(1)));
        assertThrows(AdaptiveTheorySessionService.Rejected.class,() -> tx.execute(s -> service.start(bad)));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM exams",Integer.class).intValue());

        var session=tx.execute(s -> service.start(request));
        assertNotNull(session);
        assertEquals(List.of(2,1),session.practiceIds());
        assertEquals(session,tx.execute(s -> service.start(request)));
        assertEquals(session,tx.execute(s -> service.lookup(execution,learner)));
        assertNull(tx.execute(s -> service.lookup(execution,UUID.randomUUID())));
        var changed=new AdaptiveTheorySessionService.Start(execution,proposal,learner,bank,"B","Asia/Ho_Chi_Minh",3,items);
        assertThrows(AdaptiveTheorySessionService.Rejected.class,() -> tx.execute(s -> service.start(changed)));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM exams",Integer.class).intValue());
        assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM exam_answers",Integer.class).intValue());

        Instant finalized=Instant.parse("2026-12-04T04:00:00Z");
        var exam=Exam.builder().id(execution).userId(learner).questionIds(List.of(2,1)).examType("B")
                .bankVersion(bank).mode("ADAPTIVE").status(ExamStatus.COMPLETED)
                .adaptiveLearningTimezone("Asia/Ho_Chi_Minh").totalQuestions(2).completedAt(finalized).build();
        var answers=jdbc.query("""
                SELECT question_id,question_snapshot::text FROM exam_answers WHERE exam_id=? ORDER BY question_id
                """,(r,n) -> ExamAnswer.builder().questionId(r.getInt(1)).questionSnapshot(r.getString(2))
                .selectedAnswer(n==0 ? "A" : null).isCorrect(n==0 ? Boolean.TRUE : null).build(),execution);
        var recorder=new TheoryExamLearningEventRecorder(new LearningEventOutbox(jdbc),json);
        tx.executeWithoutResult(s -> {
            recorder.record(exam,answers);
            recorder.record(exam,answers);
        });
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM learning_event_outbox",Integer.class).intValue());
        var payload=json.readTree(jdbc.queryForObject("SELECT payload::text FROM learning_event_outbox",String.class));
        assertEquals("Asia/Ho_Chi_Minh",payload.path("learningTimezone").asText());
        assertEquals(2,payload.path("items").get(0).path("practiceQuestionId").asInt());
        assertEquals("UNANSWERED",payload.path("items").get(0).path("outcome").asText());
        assertEquals("CORRECT",payload.path("items").get(1).path("outcome").asText());
        exam.setCompletedAt(finalized.plusSeconds(1));
        assertThrows(IllegalStateException.class,() -> tx.executeWithoutResult(s -> recorder.record(exam,answers)));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM learning_event_outbox",Integer.class).intValue());
        System.out.println("PASS Practice Adaptive PostgreSQL: locked order, retry, owner, immutable snapshot and outbox");
    }

    private AdaptiveTheorySessionService.Item item(int position,Question question) throws Exception {
        var proof=TheoryExamLearningEvent.proof(json,
                json.readTree(QuestionSnapshotHelper.encode(json,question)),question.getId(),bank,"B");
        return new AdaptiveTheorySessionService.Item(position,proof.contentId(),proof.practiceId(),
                proof.sourceNumber(),proof.contentVersion(),proof.sourceHash());
    }

    private Question question(int id) throws Exception {
        var tree=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree("""
                {"id":%d,"chapter":1,"sourceQuestionId":%d,"contentBuilderQuestionId":"ef40c377-5578-4e3d-9a41-%012d",
                 "questionText":"Fixture","correctAnswer":"A","questionVersion":1,"applicableLicenses":["B"],
                 "criticalLicenses":[],"isActive":true,"bankVersion":"%s"}
                """.formatted(id,id,id,bank));
        tree.put("options",json.writeValueAsString(List.of(java.util.Map.of("label","A","text","Fixture"))));
        return json.treeToValue(tree,Question.class);
    }
}
