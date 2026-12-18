package com.dts.practice.service;

import com.dts.practice.client.ProgressSyncClient;
import com.dts.practice.service.TheoryProgressEvent.Scope;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TheoryProgressDeliveryTest {
    private final Scope scope = new Scope(UUID.randomUUID(), "B", "dts-2026-600-v1");
    private final Instant now = Instant.parse("2026-12-18T07:00:10.123456Z");
    private final ObjectMapper mapper = new ObjectMapper();
    private static final String ACK = "{\"success\":true,\"data\":{\"accepted\":true}}";

    @Test
    void studyIdentityMatchesDatabasePrecisionAndSeparatesScopes() {
        var delivery = mock(TheoryProgressDelivery.class);
        var client = new ProgressSyncClient(RestClient.builder(), delivery, "http://progress.test", "key");
        client.syncQuestionProgress(scope.userId(), "B", scope.bank(), 11, 1, false,
                "REVIEW", null, false, now.plusNanos(123), "B", true);
        var captor = ArgumentCaptor.forClass(TheoryProgressEvent.class);
        verify(delivery).enqueue(captor.capture());
        var recovered = TheoryProgressEvent.study(scope, 11, 1, false, "REVIEW", null, false, now, "B", true);
        assertEquals(recovered, captor.getValue());
        var other = new Scope(scope.userId(), "A1", scope.bank());
        assertNotEquals(recovered.id(), TheoryProgressEvent.study(other, 11, 1, false,
                "REVIEW", null, false, now, "B", true).id());
    }

    @Test
    void reconciliationSendsOnlyTheMissingId() throws Exception {
        var recovery = mock(TheoryProgressRecovery.class);
        var first = TheoryProgressEvent.examMiss(scope, UUID.randomUUID(), 7, 1, false, now, "D");
        var second = TheoryProgressEvent.examMiss(scope, UUID.randomUUID(), 8, 1, false, now, "C");
        when(recovery.recent(scope, now)).thenReturn(List.of(first, second));
        var submitted = new CopyOnWriteArrayList<String>();
        var sent = new CountDownLatch(1);
        var builder = RestClient.builder().requestInterceptor((req, body, exec) -> {
            if (req.getURI().getPath().endsWith("/question-events")) {
                assertEquals("key", req.getHeaders().getFirst("X-DTS-Internal-Key"));
                assertTrue(req.getURI().toString().contains(scope.userId().toString()));
                return json("{\"success\":true,\"data\":[\"" + first.id() + "\"]}");
            }
            submitted.add(mapper.readTree(body).get("eventId").asText());
            sent.countDown();
            return json(ACK);
        });
        var delivery = new TheoryProgressDelivery(e -> {}, recovery, builder, "http://progress.test", "key");
        try {
            delivery.reconcile(scope, now);
            assertTrue(sent.await(3, TimeUnit.SECONDS));
            assertEquals(List.of(second.id().toString()), submitted);
        } finally {
            delivery.stop();
        }
    }

    @Test
    void temporaryFailureRetriesSameIdAndDoesNotBlockTheOtherQuestion() throws Exception {
        var first = TheoryProgressEvent.examMiss(scope, UUID.randomUUID(), 7, 1, false, now, "D");
        var second = TheoryProgressEvent.examMiss(scope, UUID.randomUUID(), 8, 1, false, now, "C");
        var attempts = new AtomicInteger();
        var other = new CountDownLatch(1);
        var retry = new CountDownLatch(1);
        var builder = RestClient.builder().requestInterceptor((req, body, exec) -> {
            UUID id = UUID.fromString(mapper.readTree(body).get("eventId").asText());
            if (first.id().equals(id)) {
                if (attempts.incrementAndGet() == 1)
                    return new MockClientHttpResponse(new byte[0], HttpStatus.SERVICE_UNAVAILABLE);
                retry.countDown();
            } else if (second.id().equals(id)) {
                other.countDown();
            }
            return json(ACK);
        });
        var delivery = new TheoryProgressDelivery(e -> {}, mock(TheoryProgressRecovery.class),
                builder, "http://progress.test", "key");
        try {
            delivery.afterCommit(first);
            delivery.afterCommit(second);
            assertTrue(other.await(3, TimeUnit.SECONDS));
            assertTrue(retry.await(5, TimeUnit.SECONDS));
            assertEquals(2, attempts.get());
        } finally {
            delivery.stop();
        }
    }

    private MockClientHttpResponse json(String body) {
        var result = new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
        result.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        return result;
    }
}
