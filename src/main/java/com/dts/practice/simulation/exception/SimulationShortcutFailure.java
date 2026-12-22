package com.dts.practice.simulation.exception;

import org.springframework.http.HttpStatus;
public final class SimulationShortcutFailure extends RuntimeException {
    public final HttpStatus status;public final String code;
    public SimulationShortcutFailure(HttpStatus status,String code,String message){super(message);this.status=status;this.code=code;}
    public static SimulationShortcutFailure conflict(String code){return new SimulationShortcutFailure(HttpStatus.CONFLICT,"SIMULATION_SHORTCUT_"+code,code);}
    public static SimulationShortcutFailure invalid(){return new SimulationShortcutFailure(HttpStatus.BAD_REQUEST,"SIMULATION_SHORTCUT_INVALID_REQUEST","Invalid shortcut request");}
    public static SimulationShortcutFailure unavailable(){return new SimulationShortcutFailure(HttpStatus.SERVICE_UNAVAILABLE,"SIMULATION_SHORTCUT_UNAVAILABLE","Shortcut migration/configuration is not ready");}
}
