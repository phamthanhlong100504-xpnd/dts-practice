package com.dts.practice.adminpresets;

import com.dts.practice.exception.BusinessException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class PresetBatchUpdateQueue {
    static final int BATCH_SIZE = 15;
    private static final Logger log = LoggerFactory.getLogger(PresetBatchUpdateQueue.class);

    public enum Outcome { PENDING, UPDATED, SKIPPED, FAILED }
    public record Item(UUID presetId, String code, String title, Outcome outcome, UUID newVersionId, String message) { }
    public record Snapshot(UUID id, boolean running, List<Item> items) { }

    private final PresetPublicationService publication;
    private volatile Job latest;

    public PresetBatchUpdateQueue(PresetPublicationService publication) {
        this.publication = publication;
    }

    public synchronized Snapshot start(UUID actor) {
        var job = latest;
        if (job != null) {
            var existing = job.snapshot();
            if (existing.running()) return existing;
        }
        var items = publication.listAffectedPresets().stream()
                .filter(candidate -> "PUBLISHED".equals(candidate.status()) && !candidate.missingQuestions().isEmpty()
                        && candidate.missingQuestions().stream().allMatch(question -> question.suggestedQuestionId() != null
                            && "REPLACED".equals(question.resolutionType())))
                .map(candidate -> new Item(candidate.presetId(), candidate.code(), candidate.title(), Outcome.PENDING, null, null))
                .toList();
        if (items.isEmpty()) throw BusinessException.conflict("Hiện không có bộ đề đủ điều kiện cập nhật hàng loạt.");
        job = new Job(actor, items);
        latest = job;
        return job.snapshot();
    }

    public Snapshot current() {
        var job = latest;
        return job == null ? new Snapshot(null, false, List.of()) : job.snapshot();
    }

    @Scheduled(scheduler = "presetBatchScheduler", fixedDelay = 1000)
    void runBatch() {
        var job = latest;
        if (job == null) return;
        // A dedicated single-thread scheduler runs at most one batch at a time.
        for (var item : job.nextBatch()) {
            if (Thread.currentThread().isInterrupted()) return;
            job.complete(process(job, item));
        }
    }

    private Item process(Job job, Item item) {
        try {
            var receipt = publication.replaceQueuedPreset(item.presetId(), job.actor);
            if (receipt.isPresent()) return result(item, Outcome.UPDATED, receipt.get().versionId(), null);
            return result(item, Outcome.SKIPPED, null, "Phiên bản đã được xử lý hoặc không còn cần cập nhật.");
        } catch (BusinessException failure) {
            return result(item, Outcome.FAILED, null, failure.getMessage());
        } catch (RuntimeException failure) {
            log.error("Bulk preset update failed, jobId={}, presetId={}", job.id, item.presetId(), failure);
            return result(item, Outcome.FAILED, null, "Không thể cập nhật bộ đề. Hãy mở chi tiết để kiểm tra.");
        }
    }

    private static Item result(Item item, Outcome outcome, UUID newVersionId, String message) {
        return new Item(item.presetId(), item.code(), item.title(), outcome, newVersionId, message);
    }

    private static final class Job {
        private final UUID id = UUID.randomUUID();
        private final UUID actor;
        private final List<Item> items;
        private int completed;

        private Job(UUID actor, List<Item> items) {
            this.actor = actor;
            this.items = new ArrayList<>(items);
        }

        private synchronized Snapshot snapshot() {
            return new Snapshot(id, completed < items.size(), List.copyOf(items));
        }

        private synchronized List<Item> nextBatch() {
            return List.copyOf(items.subList(completed, Math.min(completed + BATCH_SIZE, items.size())));
        }

        private synchronized void complete(Item result) {
            items.set(completed, result);
            completed++;
        }
    }
}
