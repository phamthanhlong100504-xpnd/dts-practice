package com.dts.practice.learning;

import com.dts.practice.entity.Exam;
import com.dts.practice.entity.ExamAnswer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@ConditionalOnProperty(name = "practice.learning-events.enabled", havingValue = "true")
public class TheoryExamLearningEventRecorder {
    private static final Logger LOG = LoggerFactory.getLogger(TheoryExamLearningEventRecorder.class);
    private final LearningEventOutbox outbox;
    private final ObjectMapper json;

    public TheoryExamLearningEventRecorder(LearningEventOutbox outbox, ObjectMapper json) {
        this.outbox = outbox;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(Exam exam, List<ExamAnswer> answers) {
        if (exam == null) return;
        TheoryExamLearningEvent event;
        try {
            event = TheoryExamLearningEvent.create(exam, answers, json);
        } catch (TheoryExamLearningEvent.Unverified rejected) {
            if ("ADAPTIVE".equals(exam.getMode())) throw rejected;
            // Historical snapshots may predate source identity capture.
            LOG.warn("Learning result not eligible for publication: exam={}, reason={}", exam.getId(), rejected.getMessage());
            return;
        }
        outbox.enqueue(exam, event);
    }
}
