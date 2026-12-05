package com.dts.practice.learning;

import com.dts.practice.entity.Question;
import com.dts.practice.repository.QuestionRepository;
import com.dts.practice.service.CurrentQuestionBank;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PracticeTheoryCatalogTest {
    private final ObjectMapper json=new ObjectMapper();

    @Test
    void liveProofExcludesArchivedWrongLicenseAndUnverifiedRows() throws Exception {
        String bank=CurrentQuestionBank.currentVersion();
        var repo=mock(QuestionRepository.class);
        var valid=question(1,true,"B",bank);
        var inactive=question(2,false,"B",bank);
        var wrong=question(3,true,"C1",bank);
        var unknown=question(4,true,"B",bank);
        unknown.setContentBuilderQuestionId(null);
        when(repo.findByBankVersion(bank)).thenReturn(List.of(inactive,unknown,valid,wrong));
        var result=new PracticeTheoryCatalog(repo,json).current("B");
        assertEquals(1,result.excluded());
        assertEquals(1,result.items().size());
        assertEquals(valid.getContentBuilderQuestionId(),result.items().getFirst().contentId());
        assertEquals(1,result.items().getFirst().practiceId());
        assertTrue(result.items().getFirst().sourceHash().matches("[0-9a-f]{64}"));
        assertFalse(json.writeValueAsString(result).contains("correctAnswer"));
        assertThrows(IllegalArgumentException.class,() -> new PracticeTheoryCatalog(repo,json).current("UNKNOWN"));
    }

    @Test
    void finalizedManifestUsesTheSameDigestAndDoesNotHideContentChanges() throws Exception {
        var answers=TheoryExamLearningEventTest.answers();
        var first=answers.getFirst();
        var original=json.readTree(first.getQuestionSnapshot());
        var expected=TheoryExamLearningEvent.proof(json,original,1,"fixture-theory","B");
        assertEquals("a785e2c835f1b1d16fdb26dbebaf88fad14d41e7052619bfa3b6bd295bdcbff5",expected.sourceHash());
        var event=TheoryExamLearningEvent.create(TheoryExamLearningEventTest.exam(),answers,json);
        var raw=json.readTree(LearningEventCodec.encode(event.payload()));
        assertEquals(expected.sourceHash(),raw.path("items").path(0).path("sourceContentHash").asText());
        var altered=((com.fasterxml.jackson.databind.node.ObjectNode)original.deepCopy()).put("correctAnswer","B");
        assertNotEquals(expected.sourceHash(),
                TheoryExamLearningEvent.proof(json,altered,1,"fixture-theory","B").sourceHash());
        System.out.println("PASS Practice source proof: shared scoring snapshot digest and content drift");
    }

    private Question question(int id,boolean active,String license,String bank) throws Exception {
        var question=json.readTree("""
                {"id":%d,"chapter":1,"sourceQuestionId":%d,"contentBuilderQuestionId":"ef40c377-5578-4e3d-9a41-%012d",
                 "questionText":"Fixture","correctAnswer":"A","questionVersion":1,"applicableLicenses":["%s"],
                 "criticalLicenses":[],"isActive":%s,"bankVersion":"%s"}
                """.formatted(id,id,id,license,active,bank));
        ((com.fasterxml.jackson.databind.node.ObjectNode)question).put("options",
                json.writeValueAsString(List.of(java.util.Map.of("label","A","text","Fixture"))));
        return json.treeToValue(question,Question.class);
    }
}
