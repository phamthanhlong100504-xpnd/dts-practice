package com.dts.practice.learning;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "practice.learning-events.enabled", havingValue = "true")
public class LearningEventOutboxPublisher {
    private static final Logger LOG = LoggerFactory.getLogger(LearningEventOutboxPublisher.class);
    private final LearningEventOutbox outbox;
    private final KafkaTemplate<String, String> kafka;
    private final String topic;

    public LearningEventOutboxPublisher(LearningEventOutbox outbox,
            @Qualifier("practiceResultKafkaTemplate") KafkaTemplate<String, String> kafka,
            @Value("${practice.learning-events.topic}") String topic,
            @Value("${practice.learning-progress.topic:dts.practice.learning-progress.v1}") String legacyTopic) {
        if (topic.isBlank() || legacyTopic.equals(topic)) {
            throw new IllegalArgumentException("Learning events require a distinct Kafka topic");
        }
        this.outbox = outbox;
        this.kafka = kafka;
        this.topic = topic;
    }

    @Scheduled(scheduler = "practiceHistoryScheduler", fixedDelayString = "${practice.learning-events.poll-ms:1000}")
    public void publishPending() {
        for (LearningEventOutbox.Claim claim : outbox.claimOne()) {
            try {
                kafka.send(topic, claim.userId().toString(), claim.payload()).get(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                // The next worker can recover the expired lease.
                return;
            } catch (Exception failed) {
                outbox.retry(claim, "KAFKA_SEND_FAILED");
                return;
            }
            if (!outbox.published(claim)) {
                LOG.warn("Learning event send completed after its lease: outboxSequence={}", claim.sequence());
            }
        }
    }
}
