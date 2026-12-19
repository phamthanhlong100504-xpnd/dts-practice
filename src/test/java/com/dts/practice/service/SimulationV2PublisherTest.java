package com.dts.practice.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SimulationV2PublisherTest {
    @Test @SuppressWarnings("unchecked")
    void afterCommitOnlyAndStableKeyForUnanswered() throws Exception {
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        var mapper = new ObjectMapper().findAndRegisterModules();
        var publisher = new LearningProgressEventPublisher(kafka,null,mapper,"topic",true);
        var attempt = UUID.randomUUID();
        var user = UUID.randomUUID();
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            publisher.publishSimulationPractice(attempt,user,"B","dts-simulation-120-mp4-v2",
                    23,0,null,20000,Instant.now());
            verifyNoInteractions(kafka);
            var hook = TransactionSynchronizationManager.getSynchronizations().get(0);
            when(kafka.send(eq("topic"),eq(user.toString()),anyString())).thenReturn(CompletableFuture.completedFuture(null));
            hook.afterCommit();
            var json = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(kafka).send(eq("topic"),eq(user.toString()),json.capture());
            var item = mapper.readTree(json.getValue()).path("items").get(0);
            assertEquals("UNANSWERED",item.path("outcome").asText());
            assertFalse(item.hasNonNull("score"));
            assertEquals("sim-practice-"+attempt+"-scenario-23",item.path("sourceOutcomeKey").asText());
            publisher.publishSimulationPractice(UUID.randomUUID(),user,"B","dts-simulation-120-mp4-v2",
                    24,0,1000,20000,Instant.now());
            TransactionSynchronizationManager.getSynchronizations().get(1).afterCompletion(1);
            verifyNoMoreInteractions(kafka);
        } finally {
            TransactionSynchronizationManager.clear();
        }
    }
}
