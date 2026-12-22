package com.dts.practice.simulation.service;
import org.springframework.stereotype.Component;
import java.time.Instant;
@Component
public class SimulationLearningClock {public Instant now() {return Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);}}
