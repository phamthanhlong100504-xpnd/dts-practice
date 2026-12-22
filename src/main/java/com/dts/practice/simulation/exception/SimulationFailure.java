package com.dts.practice.simulation.exception;

import com.dts.practice.exception.BusinessException;
import org.springframework.http.HttpStatus;

public final class SimulationFailure {
    private SimulationFailure() {}
    public static BusinessException unavailable() {return BusinessException.of("SIMULATION_DEPENDENCY_UNAVAILABLE","Simulation content is temporarily unavailable",HttpStatus.SERVICE_UNAVAILABLE);}
    public static BusinessException invalid(String message) {return BusinessException.of("SIMULATION_INVALID_REQUEST",message,HttpStatus.BAD_REQUEST);}
    public static BusinessException notFound() {return BusinessException.of("SIMULATION_NOT_FOUND","Published simulation content not found",HttpStatus.NOT_FOUND);}
    public static BusinessException unauthorized() {return BusinessException.of("SIMULATION_UNAUTHORIZED","A valid access token is required",HttpStatus.UNAUTHORIZED);}
    public static BusinessException forbidden() {return BusinessException.of("SIMULATION_FORBIDDEN","Simulation permission required",HttpStatus.FORBIDDEN);}
}
