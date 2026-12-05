package com.dts.practice.learning;

import com.dts.practice.entity.Question;
import com.dts.practice.repository.QuestionRepository;
import com.dts.practice.service.CurrentQuestionBank;
import com.dts.practice.service.QuestionSnapshotHelper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@ConditionalOnProperty(name={"practice.adaptive-theory.enabled","practice.learning-events.enabled"},havingValue="true")
public class AdaptiveTheorySessionService {
    private static final Set<String> LICENSES =
            Set.of("A1","A","B1","B","C1","C","D1","D2","D","BE","C1E","CE","D1E","D2E","DE");
    private final JdbcTemplate jdbc;
    private final QuestionRepository questions;
    private final ObjectMapper json;

    public AdaptiveTheorySessionService(JdbcTemplate jdbc,QuestionRepository questions,ObjectMapper json) {
        this.jdbc=jdbc;
        this.questions=questions;
        this.json=json;
    }

    public record Item(int position,UUID contentId,int practiceId,int sourceNumber,int contentVersion,String practiceHash) {}
    public record Start(UUID executionId,UUID proposalId,UUID userId,String bankVersion,String licenseClass,
                        String timezone,int durationMinutes,List<Item> items) {}
    public record Session(UUID sessionId,UUID userId,String bankVersion,String licenseClass,String status,
                          List<Integer> practiceIds) {}

    @Transactional
    public Session start(Start request) {
        validate(request);
        String hash=requestHash(request);
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",rs -> {},
                "adaptive-theory:"+request.executionId());
        var existing=find(request.executionId());
        if (existing!=null) {
            if (!request.userId().equals(existing.session().userId()) || !hash.equals(existing.hash())) {
                throw new Rejected("ADAPTIVE_REQUEST_CONFLICT");
            }
            return existing.session();
        }
        if (!CurrentQuestionBank.currentVersion().equals(request.bankVersion())) {
            throw new Rejected("ADAPTIVE_BANK_CHANGED");
        }

        var ids=request.items().stream().map(Item::practiceId).toList();
        String csv=ids.stream().map(String::valueOf).collect(Collectors.joining(","));
        var locked=jdbc.query("""
                SELECT id FROM public.questions
                WHERE id=ANY(string_to_array(?,',')::integer[]) AND bank_version=?
                  AND is_active AND deleted_at IS NULL
                ORDER BY id FOR SHARE
                """,(r,n) -> r.getInt("id"),csv,request.bankVersion());
        if (locked.size()!=ids.size()) throw new Rejected("ADAPTIVE_CONTENT_UNAVAILABLE");
        var byId=new HashMap<Integer,Question>();
        questions.findAllById(locked).forEach(q -> byId.put(q.getId(),q));
        var answerSnapshots=new ArrayList<Object[]>();
        for (Item item : request.items()) {
            var question=byId.get(item.practiceId());
            if (question==null) throw new Rejected("ADAPTIVE_CONTENT_UNAVAILABLE");
            String snapshot=QuestionSnapshotHelper.encode(json,question);
            var proof=proof(snapshot,item.practiceId(),request);
            if (!item.contentId().equals(proof.contentId()) || item.sourceNumber()!=proof.sourceNumber()
                    || item.contentVersion()!=proof.contentVersion() || !item.practiceHash().equals(proof.sourceHash())) {
                throw new Rejected("ADAPTIVE_CONTENT_CHANGED");
            }
            answerSnapshots.add(new Object[]{request.executionId(),item.practiceId(),snapshot});
        }

        try {
            jdbc.update("""
                    INSERT INTO public.exams(id,user_id,exam_type,bank_version,question_ids,current_question_id,
                        total_questions,duration_minutes,expires_at,mode,status,started_at,adaptive_request_hash,
                        adaptive_learning_timezone)
                    VALUES (?,?,?,?,string_to_array(?,',')::integer[],?,?,?,
                        statement_timestamp()+make_interval(mins=>?),'ADAPTIVE','IN_PROGRESS',
                        statement_timestamp(),?,?)
                    """,request.executionId(),request.userId(),request.licenseClass(),request.bankVersion(),csv,
                    ids.get(0),ids.size(),request.durationMinutes(),request.durationMinutes(),hash,request.timezone());
        } catch (DuplicateKeyException conflict) {
            // Avoid replacing an existing regular exam or partial commit on an active-slot conflict.
            throw new Rejected("ADAPTIVE_ACTIVE_SESSION_CONFLICT");
        }
        jdbc.batchUpdate("""
                INSERT INTO public.exam_answers(exam_id,question_id,question_snapshot)
                VALUES (?,?,?::jsonb)
                """,answerSnapshots);
        return new Session(request.executionId(),request.userId(),request.bankVersion(),
                request.licenseClass(),"IN_PROGRESS",ids);
    }

    @Transactional(readOnly=true)
    public Session lookup(UUID executionId,UUID owner) {
        var existing=find(executionId);
        if (existing==null || !owner.equals(existing.session().userId())) return null;
        return existing.session();
    }

    private Stored find(UUID id) {
        return jdbc.query("""
                SELECT id,user_id,bank_version,exam_type,status,array_to_string(question_ids,',') AS ordered,
                       adaptive_request_hash FROM public.exams WHERE id=? AND mode='ADAPTIVE'
                """,(r,n) -> new Stored(new Session(r.getObject("id",UUID.class),r.getObject("user_id",UUID.class),
                r.getString("bank_version"),r.getString("exam_type"),r.getString("status"),
                java.util.Arrays.stream(r.getString("ordered").split(",")).map(Integer::valueOf).toList()),
                r.getString("adaptive_request_hash")),id).stream().findFirst().orElse(null);
    }

    private TheoryExamLearningEvent.ContentProof proof(String snapshot,int practiceId,Start request) {
        try {
            if (snapshot==null) throw new Rejected("ADAPTIVE_CONTENT_UNVERIFIED");
            return TheoryExamLearningEvent.proof(json,json.readTree(snapshot),practiceId,request.bankVersion(),request.licenseClass());
        } catch (JsonProcessingException | TheoryExamLearningEvent.Unverified failure) {
            throw new Rejected("ADAPTIVE_CONTENT_UNVERIFIED");
        }
    }

    private static void validate(Start request) {
        if (request==null || request.executionId()==null || request.proposalId()==null || request.userId()==null
                || request.bankVersion()==null || request.bankVersion().isBlank() || request.bankVersion().length()>64
                || request.licenseClass()==null || !LICENSES.contains(request.licenseClass())
                || request.items()==null || request.items().size()<2 || request.items().size()>50
                || request.durationMinutes()<1 || request.durationMinutes()>240
                || request.timezone()==null || request.timezone().length()>64
                || !ZoneId.getAvailableZoneIds().contains(request.timezone())) {
            throw new Rejected("INVALID_ADAPTIVE_REQUEST");
        }
        var content=new HashSet<UUID>();
        var practice=new HashSet<Integer>();
        var numbers=new HashSet<Integer>();
        for (int i=0;i<request.items().size();i++) {
            var row=request.items().get(i);
            if (row==null || row.position()!=i+1 || row.contentId()==null || row.practiceId()<1
                    || row.sourceNumber()<1 || row.contentVersion()<1 || row.practiceHash()==null
                    || !row.practiceHash().matches("[0-9a-f]{64}") || !content.add(row.contentId())
                    || !practice.add(row.practiceId()) || !numbers.add(row.sourceNumber())) {
                throw new Rejected("INVALID_ADAPTIVE_ORDER");
            }
        }
    }

    private static String requestHash(Start request) {
        var items=request.items().stream().map(i -> Map.of("position",i.position(),"contentId",i.contentId().toString(),
                "practiceId",i.practiceId(),"sourceNumber",i.sourceNumber(),"contentVersion",i.contentVersion(),
                "practiceHash",i.practiceHash())).toList();
        return LearningEventCodec.sha256(Map.of("schemaVersion",1,"executionId",request.executionId().toString(),
                "proposalId",request.proposalId().toString(),"userId",request.userId().toString(),
                "bankVersion",request.bankVersion(),"licenseClass",request.licenseClass(),"timezone",request.timezone(),
                "durationMinutes",request.durationMinutes(),"items",items));
    }

    private record Stored(Session session,String hash) {}
    public static final class Rejected extends IllegalStateException {
        Rejected(String code) { super(code); }
    }
}
