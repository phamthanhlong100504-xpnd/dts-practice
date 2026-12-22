package com.dts.practice.simulation;

import com.dts.practice.service.LearningProgressEventPublisher;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.mockito.Mockito.*;
import com.dts.practice.simulation.model.SimulationBank;
import com.dts.practice.simulation.model.SimulationLearningModel;
import com.dts.practice.simulation.repository.SimulationLearningRepository;
import com.dts.practice.simulation.security.SimulationAccess;
import com.dts.practice.simulation.service.SimulationLearningClock;
import com.dts.practice.simulation.service.SimulationLearningService;
import com.dts.practice.simulation.service.SimulationProgressSyncService;

class SimulationV2CompletionTest {
    @ParameterizedTest
    @ValueSource(booleans = {true,false})
    void onlyFirstCompletionPublishes(boolean clicked) {
        var access = mock(SimulationAccess.class);
        var repo = mock(SimulationLearningRepository.class);
        var clock = mock(SimulationLearningClock.class);
        var ai = mock(LearningProgressEventPublisher.class);
        var service = new SimulationLearningService(access,null,repo,null,clock,ai,null);
        var now = Instant.now();
        var r = new SimulationLearningModel.Row();
        r.id=UUID.randomUUID(); r.user=UUID.randomUUID(); r.playbackId=UUID.randomUUID();
        r.bank=SimulationProgressSyncService.MP4; r.number=3; r.license="B"; r.duration=10000;
        r.status="PLAYING"; r.segmentStarted=now.minusSeconds(9); r.lastObserved=now;
        r.snapshot=mock(SimulationBank.Scenario.class);
        when(r.snapshot.scoringTimeline()).thenReturn(new SimulationBank.Timeline(9000,9100,9200,9300,9400,9500));
        when(access.learn()).thenReturn(new SimulationAccess.Actor(r.user,"test"));
        when(repo.encode(any())).thenAnswer(invocation -> invocation.getArgument(0).toString());
        when(repo.get(r.user,r.id,true)).thenReturn(r);
        when(clock.now()).thenReturn(now);
        if (clicked) service.response(r.id,new SimulationLearningModel.Event(UUID.randomUUID(),r.playbackId,9000));
        verifyNoInteractions(ai);
        var end = now.plusSeconds(1);
        when(clock.now()).thenReturn(end);
        for (int i=0; i<2; i++) service.complete(r.id,new SimulationLearningModel.Event(UUID.randomUUID(),r.playbackId,10000));
        verify(ai).publishSimulationPractice(r.id,r.user,"B",r.bank,3,clicked?5:0,clicked?9000:null,10000,end);
        verifyNoMoreInteractions(ai);
    }
}
