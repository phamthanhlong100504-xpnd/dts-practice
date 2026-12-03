package com.dts.practice.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic reconciliation job pulling the latest published theory questions from dts-content-builder
 * so missed HTTP webhooks self-heal automatically.
 */
@Component
@ConditionalOnProperty(name = "practice.question-sync.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class ContentBuilderQuestionSyncScheduler {

    private final ContentBuilderQuestionSyncService syncService;

    @Scheduled(
            initialDelayString = "${practice.question-sync.initial-delay-ms:30000}",
            fixedDelayString = "${practice.question-sync.poll-ms:300000}"
    )
    public void reconcile() {
        try {
            syncService.syncCurrentBank();
        } catch (Exception ex) {
            log.debug("Scheduled Content Builder question reconciliation skipped: {}", ex.getMessage());
        }
    }
}
