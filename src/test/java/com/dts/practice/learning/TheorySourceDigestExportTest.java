package com.dts.practice.learning;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named="DTS_THEORY_SOURCE_AUDIT",matches="^D:\\\\DTS-audits\\\\theory-source-audit-[0-9a-f]{12}$")
class TheorySourceDigestExportTest {
    @Test
    void hashesTheExportedQuestionRevisionsWithPracticeProductionCode() throws Exception {
        Path root=Path.of(System.getenv("DTS_THEORY_SOURCE_AUDIT"));
        var json=new ObjectMapper();
        var rows=json.readTree(Files.readString(root.resolve("practice-theory.json")));
        assertTrue(rows.isArray() && rows.size() <= 1000);
        var output=new ArrayList<TheoryExamLearningEvent.ContentProof>();
        for (var row : rows) {
            if (!row.path("is_active").asBoolean() || !row.path("deleted_at").isNull()) continue;
            var licenses=row.path("applicable_licenses");
            if (!licenses.isArray() || licenses.isEmpty()) continue;
            var snapshot=json.createObjectNode();
            snapshot.set("id",row.path("practice_id"));
            snapshot.set("sourceQuestionId",row.path("source_question_id"));
            snapshot.set("bankVersion",row.path("bank_version"));
            snapshot.set("questionText",row.path("question_text"));
            snapshot.set("options",row.path("options"));
            snapshot.set("correctAnswer",row.path("correct_answer"));
            snapshot.set("mediaFileId",row.path("media_file_id"));
            var identity=snapshot.putObject("learningIdentity");
            identity.set("contentBuilderQuestionId",row.path("content_builder_question_id"));
            identity.set("questionVersion",row.path("question_version"));
            identity.set("applicableLicenses",licenses);
            identity.set("criticalLicenses",row.path("critical_licenses"));
            try {
                output.add(TheoryExamLearningEvent.proof(json,snapshot,row.path("practice_id").asInt(),
                        row.path("bank_version").asText(),licenses.get(0).asText()));
            } catch (TheoryExamLearningEvent.Unverified invalid) {
                // The reconciliation reports the missing source digest by question number.
            }
        }
        Files.writeString(root.resolve("practice-java-digests.json"),json.writeValueAsString(output),
                StandardOpenOption.CREATE_NEW);
        System.out.println("PASS Practice source digest export: "+output.size());
    }
}
