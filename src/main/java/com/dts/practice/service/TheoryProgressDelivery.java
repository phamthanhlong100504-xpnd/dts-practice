package com.dts.practice.service;

import com.dts.practice.client.ApiResponseDto;
import com.dts.practice.client.ProgressSyncClient;
import com.dts.practice.service.TheoryProgressEvent.Scope;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Best-effort fast delivery. The existing source records are used to recover after restart. */
@Service
@Lazy(false)
@Slf4j
public class TheoryProgressDelivery {
    private final ApplicationEventPublisher publisher;
    private final TheoryProgressRecovery recovery;
    private final RestClient client;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(2,
            Thread.ofPlatform().daemon().name("theory-delivery-", 0).factory());
    private final Set<UUID> pending = ConcurrentHashMap.newKeySet();
    private final LinkedHashMap<Scope, Instant> checked = new LinkedHashMap<>();

    public TheoryProgressDelivery(ApplicationEventPublisher publisher, TheoryProgressRecovery recovery,
            RestClient.Builder builder,
            @Value("${exam.progress-outbox.progress-url:${PROGRESS_SERVICE_URL:http://dts-progress:8083}}") String url,
            @Value(ProgressSyncClient.INTERNAL_KEY_PROPERTY) String key) {
        this.publisher = publisher;
        this.recovery = recovery;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(5000);
        this.client = builder.baseUrl(url).requestFactory(factory)
                .defaultHeader("X-DTS-Internal-Key", key).build();
        worker.setRejectedExecutionHandler(new ScheduledThreadPoolExecutor.DiscardPolicy());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(TheoryProgressEvent event) {
        publisher.publishEvent(event);
    }

    @TransactionalEventListener
    public void afterCommit(TheoryProgressEvent event) {
        if (pending.size() >= 4096) {
            log.warn("Theory delivery at capacity, deferring {} to reconciliation", event.id());
        } else if (pending.add(event.id())) {
            worker.execute(() -> send(event, 0));
        }
    }

    private void send(TheoryProgressEvent event, int attempt) {
        try {
            var ack = client.post().uri("/internal/v1/practice/question-progress")
                    .contentType(MediaType.APPLICATION_JSON).body(event.payload()).retrieve()
                    .body(new ParameterizedTypeReference<ApiResponseDto<Map<String, Boolean>>>() {});
            if (ack == null || !Boolean.TRUE.equals(ack.success()) || ack.data() == null
                    || !Boolean.TRUE.equals(ack.data().get("accepted"))) {
                throw new IllegalStateException("Missing Progress acknowledgement");
            }
        } catch (RuntimeException ex) {
            if (attempt < 5 && !worker.isShutdown()) {
                worker.schedule(() -> send(event, attempt + 1), 2L << attempt, TimeUnit.SECONDS);
                return;
            }
            log.warn("Deferring event {} to reconciliation after {} attempts ({})",
                    event.id(), attempt + 1, ex.getClass().getSimpleName());
        }
        pending.remove(event.id());
    }

    // Triggered by an authenticated catalog read or the learner's wrong/critical session.
    @EventListener
    public void onStudyAccess(Scope scope) {
        if (scope.userId() == null || scope.license() == null
                || !TheoryBankScoringPolicy.usesModernExamMatrix(scope.bank())) return;
        Instant now = Instant.now();
        synchronized (checked) {
            if (checked.getOrDefault(scope, Instant.EPOCH).isAfter(now)) return;
            checked.put(scope, now.plusSeconds(60));
            if (checked.size() > 2048) checked.pollFirstEntry();
        }
        worker.execute(() -> {
            try {
                reconcile(scope, now);
            } catch (RuntimeException ex) {
                log.warn("Theory reconciliation deferred to next study access ({})",
                        ex.getClass().getSimpleName());
            }
        });
    }

    void reconcile(Scope scope, Instant now) {
        var events = recovery.recent(scope, now);
        for (int i = 0; i < events.size(); i += 50) {
            var batch = events.subList(i, Math.min(i + 50, events.size()));
            String ids = batch.stream().map(e -> e.id().toString()).collect(Collectors.joining(","));
            var response = client.get().uri(uri -> uri
                    .path("/internal/v1/practice/users/{user}/question-events")
                    .queryParam("licenseClass", scope.license()).queryParam("bankVersion", scope.bank())
                    .queryParam("ids", ids).build(scope.userId()))
                    .retrieve().body(new ParameterizedTypeReference<ApiResponseDto<Set<UUID>>>() {});
            if (response == null || !Boolean.TRUE.equals(response.success()) || response.data() == null) {
                throw new IllegalStateException("Unable to verify Progress receipts");
            }
            for (var event : batch) {
                if (!response.data().contains(event.id())) afterCommit(event);
            }
        }
    }

    @PreDestroy
    public void stop() {
        worker.shutdownNow();
    }
}
