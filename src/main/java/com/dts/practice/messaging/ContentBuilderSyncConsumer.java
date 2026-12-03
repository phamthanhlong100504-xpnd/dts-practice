package com.dts.practice.messaging;

import com.dts.practice.dto.event.TheoryContentSyncEvent;
import com.dts.practice.service.ContentBuilderQuestionSyncService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
@Lazy(false)
@RequiredArgsConstructor
@Slf4j
public class ContentBuilderSyncConsumer {

    private final ObjectMapper objectMapper;
    private final ContentBuilderQuestionSyncService syncService;

    @KafkaListener(
            topics = "${content-builder.kafka.theory-sync-topic:dts.content-builder.theory-sync.v1}",
            groupId = "${content-builder.kafka.sync-group-id:practice-content-sync-group}",
            containerFactory = "contentSyncKafkaListenerContainerFactory"
    )
    public void consume(String rawPayload) {
        if (rawPayload == null || rawPayload.isBlank()) {
            return;
        }
        try {
            TheoryContentSyncEvent event = objectMapper.readValue(rawPayload, TheoryContentSyncEvent.class);
            syncService.handleKafkaEvent(event);
        } catch (Exception ex) {
            log.error("Failed to process Content Builder Kafka sync event: {}", ex.getMessage(), ex);
            throw new IllegalStateException("Content Builder Kafka sync failure", ex);
        }
    }
}
