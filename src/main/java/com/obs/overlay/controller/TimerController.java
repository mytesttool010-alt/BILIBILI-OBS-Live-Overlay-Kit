package com.obs.overlay.controller;

import com.obs.overlay.service.TimerService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** REST controls used by the OBS admin dock. */
@RestController
@RequestMapping("/api/timer")
public class TimerController {
    private final TimerService timerService;

    public TimerController(TimerService timerService) {
        this.timerService = timerService;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return timerService.status();
    }

    /** Body: {@code {"mode":"COUNTDOWN"}} or {@code {"mode":"COUNTUP"}}. */
    @PostMapping("/mode")
    public Map<String, Object> setMode(@RequestBody Map<String, Object> body) {
        timerService.setMode(TimerService.TimerMode.from(stringValue(body.get("mode"), null)));
        return timerService.status();
    }

    /** Sets the countdown target. Body: {@code {"seconds": 3600}}. */
    @PostMapping("/time")
    public Map<String, Object> setTime(@RequestBody Map<String, Object> body) {
        timerService.setTargetSeconds(toLong(body.get("seconds"), "seconds"));
        return timerService.status();
    }

    @PostMapping("/start")
    public Map<String, Object> start() {
        timerService.start();
        return timerService.status();
    }

    @PostMapping("/pause")
    public Map<String, Object> pause() {
        timerService.pause();
        return timerService.status();
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        timerService.reset();
        return timerService.status();
    }

    /** Body: {@code {"delta": 30}}; negative values subtract time. */
    @PostMapping("/adjust")
    public Map<String, Object> adjust(@RequestBody Map<String, Object> body) {
        timerService.adjustSeconds(toLong(body.get("delta"), "delta"));
        return timerService.status();
    }

    /**
     * Updates clock presentation. Optional fields: {@code timeZone}, {@code format}.
     */
    @PostMapping("/clock")
    public Map<String, Object> configureClock(@RequestBody Map<String, Object> body) {
        Map<String, Object> payload = body == null ? Map.of() : body;
        timerService.configureClock(
                stringValue(payload.get("timeZone"), null),
                stringValue(payload.get("format"), null));
        return timerService.status();
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalidRequest(IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(Map.of("error", exception.getMessage()));
    }

    private static String stringValue(Object value, String fallback) {
        return value == null ? fallback : value.toString();
    }

    private static long toLong(Object value, String fieldName) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException(fieldName + " must be an integer");
        }
    }
}
