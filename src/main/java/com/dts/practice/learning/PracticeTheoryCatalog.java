package com.dts.practice.learning;

import com.dts.practice.repository.QuestionRepository;
import com.dts.practice.service.CurrentQuestionBank;
import com.dts.practice.service.QuestionSnapshotHelper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class PracticeTheoryCatalog {
    private static final Set<String> LICENSES =
            Set.of("A1","A","B1","B","C1","C","D1","D2","D","BE","C1E","CE","D1E","D2E","DE");
    private final QuestionRepository questions;
    private final ObjectMapper json;

    public PracticeTheoryCatalog(QuestionRepository questions,ObjectMapper json) {
        this.questions=questions;
        this.json=json;
    }

    public record Item(UUID contentId,int practiceId,int sourceNumber,int contentVersion,String sourceHash) {}
    public record Proof(int schemaVersion,String bankVersion,String licenseClass,String hashSchema,
                        String observedAt,int excluded,List<Item> items) {}

    @Transactional(readOnly=true)
    public Proof current(String license) {
        if (license==null || !LICENSES.contains(license)) throw new IllegalArgumentException("INVALID_LICENSE");
        String bank=CurrentQuestionBank.currentVersion();
        Instant observedAt=Instant.now();
        var rows=questions.findByBankVersion(bank);
        if (rows.size()>1000) throw new IllegalStateException("THEORY_CATALOG_SIZE_OUTSIDE_CONTRACT");
        var ids=new HashSet<UUID>();
        var items=new ArrayList<Item>();
        int excluded=0;
        for (var row : rows) {
            if (!Boolean.TRUE.equals(row.getIsActive()) || row.getDeletedAt()!=null
                    || row.getApplicableLicenses()==null || !row.getApplicableLicenses().contains(license)) continue;
            try {
                String snapshot=QuestionSnapshotHelper.encode(json,row);
                if (snapshot==null || row.getId()==null) {
                    excluded++;
                    continue;
                }
                var proof=TheoryExamLearningEvent.proof(json,json.readTree(snapshot),row.getId(),bank,license);
                if (!ids.add(proof.contentId())) throw new IllegalStateException("DUPLICATE_THEORY_CATALOG_ID");
                items.add(new Item(proof.contentId(),proof.practiceId(),proof.sourceNumber(),proof.contentVersion(),proof.sourceHash()));
            } catch (JsonProcessingException | TheoryExamLearningEvent.Unverified invalid) {
                excluded++;
            }
        }
        items.sort(java.util.Comparator.comparingInt(Item::sourceNumber).thenComparing(Item::contentId));
        return new Proof(1,bank,license,TheoryExamLearningEvent.CONTENT_HASH_SCHEMA,
                observedAt.toString(),excluded,List.copyOf(items));
    }
}
