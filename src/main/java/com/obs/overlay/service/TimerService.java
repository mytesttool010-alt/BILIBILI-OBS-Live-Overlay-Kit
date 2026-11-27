package com.obs.overlay.service;

import com.obs.overlay.config.AppProperties;
import com.obs.overlay.websocket.MessageBroadcaster;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** State holder and scheduler for the overlay clock and timer widget. */
@Service
public class TimerService {
    public enum TimerMode {
        COUNTDOWN, COUNTUP;

        public static TimerMode from(String value) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("timer mode is required");
            }
            try {
                return valueOf(value.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("timer mode must be COUNTDOWN or COUNTUP");
            }
        }
    }

    /** Built-in preset patterns for the digital clock display. */
    public enum ClockFormatPreset {
        H24_WITH_SECONDS("HH:mm:ss"),
        H24_NO_SECONDS("HH:mm"),
        H12_WITH_SECONDS("hh:mm:ss a"),
        H12_NO_SECONDS("hh:mm a"),
        DATE_TIME_WITH_SECONDS("yyyy-MM-dd HH:mm:ss"),
        DATE_TIME_NO_SECONDS("yyyy-MM-dd HH:mm");

        private final String pattern;

        ClockFormatPreset(String pattern) {
            this.pattern = pattern;
        }

        public String getPattern() {
            return pattern;
        }
    }

    private final MessageBroadcaster broadcaster;
    private final ReentrantLock lock = new ReentrantLock();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "overlay-timer");
        thread.setDaemon(true);
        return thread;
    });

    private AppProperties initialProperties;
    private TimerMode timerMode = TimerMode.COUNTDOWN;
    /** Countdown remaining seconds, or count-up elapsed seconds. */
    private long timerSeconds;
    private long targetSeconds;
    private boolean running;
    private ZoneId zoneId = ZoneId.of("Asia/Shanghai");
    private String clockFormat = ClockFormatPreset.H24_WITH_SECONDS.getPattern();
    private ScheduledFuture<?> tickTask;

    public TimerService(MessageBroadcaster broadcaster) {
        this.broadcaster = broadcaster;
    }

    @Autowired
    public TimerService(MessageBroadcaster broadcaster, AppProperties properties) {
        this(broadcaster);
        this.initialProperties = properties;
    }

    @PostConstruct
    void applyConfiguredDefaults() {
        if (initialProperties == null) {
            return;
        }
        AppProperties.Timer config = initialProperties.getTimer();
        lock.lock();
        try {
            timerMode = TimerMode.from(config.getMode());
            targetSeconds = Math.max(0, config.getInitialSeconds());
            timerSeconds = timerMode == TimerMode.COUNTDOWN ? targetSeconds : 0;
            zoneId = parseZoneId(config.getTimeZone());
            String configuredFormat = config.getFormat();
            clockFormat = (configuredFormat != null && !configuredFormat.isBlank())
                    ? parseClockFormat(configuredFormat)
                    : ClockFormatPreset.H24_WITH_SECONDS.getPattern();
        } finally {
            lock.unlock();
        }
    }

    public void start() {
        Map<String, Object> update;
        Map<String, Object> finished = null;
        lock.lock();
        try {
            if (running) {
                return;
            }
            if (timerMode == TimerMode.COUNTDOWN && timerSeconds == 0) {
                update = snapshotLocked(true);
                finished = new LinkedHashMap<>(update);
            } else {
                running = true;
                tickTask = scheduler.scheduleAtFixedRate(this::tick, 1, 1, TimeUnit.SECONDS);
                update = snapshotLocked(false);
            }
        } finally {
            lock.unlock();
        }
        broadcastUpdate(update);
        if (finished != null) {
            broadcaster.broadcast("TIMER_FINISHED", finished);
        }
    }

    public void pause() {
        Map<String, Object> update;
        lock.lock();
        try {
            running = false;
            cancelTickTaskLocked();
            update = snapshotLocked(false);
        } finally {
            lock.unlock();
        }
        broadcastUpdate(update);
    }

    /** Resets countdown to its target and count-up mode to 00:00:00. */
    public void reset() {
        Map<String, Object> update;
        lock.lock();
        try {
            running = false;
            cancelTickTaskLocked();
            timerSeconds = timerMode == TimerMode.COUNTDOWN ? targetSeconds : 0;
            update = snapshotLocked(false);
        } finally {
            lock.unlock();
        }
        broadcastUpdate(update);
    }

    /** Sets the countdown target, and makes the timer show that value immediately. */
    public void setTargetSeconds(long seconds) {
        if (seconds < 0) {
            throw new IllegalArgumentException("seconds must not be negative");
        }
        Map<String, Object> update;
        lock.lock();
        try {
            targetSeconds = seconds;
            if (timerMode == TimerMode.COUNTDOWN) {
                timerSeconds = seconds;
            }
            update = snapshotLocked(false);
        } finally {
            lock.unlock();
        }
        broadcastUpdate(update);
    }

    public void adjustSeconds(int delta) {
        adjustSeconds((long) delta);
    }

    public void adjustSeconds(long delta) {
        Map<String, Object> update;
        lock.lock();
        try {
            timerSeconds = Math.max(0, safeAdd(timerSeconds, delta));
            update = snapshotLocked(false);
        } finally {
            lock.unlock();
        }
        broadcastUpdate(update);
    }

    public void setMode(TimerMode mode) {
        if (mode == null) {
            throw new IllegalArgumentException("timer mode is required");
        }
        Map<String, Object> update;
        lock.lock();
        try {
            running = false;
            cancelTickTaskLocked();
            timerMode = mode;
            timerSeconds = mode == TimerMode.COUNTDOWN ? targetSeconds : 0;
            update = snapshotLocked(false);
        } finally {
            lock.unlock();
        }
        broadcastUpdate(update);
    }

    /**
     * Updates clock presentation using {@code timeZone} and {@code format} only.
     * Accepts standard Java {@link DateTimeFormatter} patterns and PRD-style {@code YYYY}/{@code DD} tokens.
     */
    public void configureClock(String timeZone, String format) {
        Map<String, Object> update;
        lock.lock();
        try {
            if (timeZone != null && !timeZone.isBlank()) {
                zoneId = parseZoneId(timeZone);
            }
            if (format != null && !format.isBlank()) {
                clockFormat = parseClockFormat(format);
            }
            update = snapshotLocked(false);
        } finally {
            lock.unlock();
        }
        broadcastUpdate(update);
    }

    public Map<String, Object> status() {
        lock.lock();
        try {
            return snapshotLocked(false);
        } finally {
            lock.unlock();
        }
    }

    private void tick() {
        Map<String, Object> update;
        Map<String, Object> finished = null;
        lock.lock();
        try {
            if (!running) {
                return;
            }
            if (timerMode == TimerMode.COUNTDOWN) {
                timerSeconds = Math.max(0, timerSeconds - 1);
                if (timerSeconds == 0) {
                    running = false;
                    cancelTickTaskLocked();
                    update = snapshotLocked(true);
                    finished = new LinkedHashMap<>(update);
                } else {
                    update = snapshotLocked(false);
                }
            } else {
                timerSeconds = safeAdd(timerSeconds, 1);
                update = snapshotLocked(false);
            }
        } finally {
            lock.unlock();
        }
        broadcastUpdate(update);
        if (finished != null) {
            broadcaster.broadcast("TIMER_FINISHED", finished);
        }
    }

    private Map<String, Object> snapshotLocked(boolean timerEnded) {
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern(clockFormat, Locale.ENGLISH);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sysTime", ZonedDateTime.now(zoneId).format(formatter));
        data.put("timerMode", timerMode.name());
        data.put("remainingSeconds", timerSeconds);
        data.put("formattedTimer", formatDuration(timerSeconds));
        data.put("isRunning", running);
        data.put("timerEnded", timerEnded);
        data.put("targetSeconds", targetSeconds);
        data.put("timeZone", zoneId.getId());
        data.put("clockFormat", clockFormat);
        return data;
    }

    private void broadcastUpdate(Map<String, Object> data) {
        broadcaster.broadcast("TIMER_UPDATE", data);
    }

    private void cancelTickTaskLocked() {
        if (tickTask != null) {
            tickTask.cancel(false);
            tickTask = null;
        }
    }

    private static String formatDuration(long seconds) {
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        long remaining = seconds % 60;
        return String.format("%02d:%02d:%02d", hours, minutes, remaining);
    }

    private static long safeAdd(long value, long delta) {
        if (delta > 0 && value > Long.MAX_VALUE - delta) {
            return Long.MAX_VALUE;
        }
        if (delta < 0 && value < Long.MIN_VALUE - delta) {
            return Long.MIN_VALUE;
        }
        return value + delta;
    }

    private static ZoneId parseZoneId(String value) {
        try {
            return ZoneId.of(value.trim());
        } catch (DateTimeException exception) {
            throw new IllegalArgumentException("Invalid time zone: " + value);
        }
    }

    private static String parseClockFormat(String format) {
        String normalized = format.trim().replace("YYYY", "yyyy").replace("DD", "dd");
        try {
            DateTimeFormatter.ofPattern(normalized, Locale.ENGLISH);
            return normalized;
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Invalid clock format: " + format);
        }
    }

    @PreDestroy
    public void destroy() {
        lock.lock();
        try {
            running = false;
            cancelTickTaskLocked();
        } finally {
            lock.unlock();
        }
        scheduler.shutdownNow();
    }
}
