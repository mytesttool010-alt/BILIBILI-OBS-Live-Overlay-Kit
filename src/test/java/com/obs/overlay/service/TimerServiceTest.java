package com.obs.overlay.service;

import com.obs.overlay.config.AppProperties;
import com.obs.overlay.websocket.MessageBroadcaster;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class TimerServiceTest {
    private static final Set<String> EXPECTED_STATUS_KEYS = Set.of(
            "sysTime",
            "timerMode",
            "remainingSeconds",
            "formattedTimer",
            "isRunning",
            "timerEnded",
            "targetSeconds",
            "timeZone",
            "clockFormat"
    );

    private MessageBroadcaster broadcaster;
    private TimerService timerService;

    @BeforeEach
    void setUp() {
        broadcaster = mock(MessageBroadcaster.class);
        timerService = new TimerService(broadcaster);
    }

    @AfterEach
    void tearDown() {
        timerService.destroy();
    }

    @Test
    void countdownAdjustmentNeverDropsBelowZeroAndBroadcastsRequiredFields() {
        timerService.setTargetSeconds(90);
        timerService.adjustSeconds(-200);

        Map<String, Object> status = timerService.status();
        assertEquals("COUNTDOWN", status.get("timerMode"));
        assertEquals(0L, status.get("remainingSeconds"));
        assertEquals("00:00:00", status.get("formattedTimer"));
        assertEquals(EXPECTED_STATUS_KEYS, status.keySet());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> data = ArgumentCaptor.forClass(Map.class);
        verify(broadcaster, atLeastOnce()).broadcast(eq("TIMER_UPDATE"), data.capture());
        Map<String, Object> event = data.getValue();
        assertEquals(EXPECTED_STATUS_KEYS, event.keySet());
    }

    @Test
    void countupStartsFromZeroAndResetRestoresZero() {
        timerService.setMode(TimerService.TimerMode.COUNTUP);
        timerService.adjustSeconds(15);
        assertEquals(15L, timerService.status().get("remainingSeconds"));

        timerService.reset();
        Map<String, Object> status = timerService.status();
        assertEquals("COUNTUP", status.get("timerMode"));
        assertEquals(0L, status.get("remainingSeconds"));
        assertFalse((Boolean) status.get("isRunning"));
    }

    @Test
    void zeroCountdownEmitsFinishedSignalWithoutStartingScheduler() {
        timerService.setTargetSeconds(0);
        timerService.start();

        assertFalse((Boolean) timerService.status().get("isRunning"));
        verify(broadcaster).broadcast(eq("TIMER_FINISHED"), any(Map.class));
    }

    @Test
    void configureClockSwitchesPresetFormatsAndExposesCleanStatusKeys() {
        timerService.configureClock("Asia/Shanghai", TimerService.ClockFormatPreset.H24_NO_SECONDS.getPattern());
        Map<String, Object> status24NoSec = timerService.status();
        assertEquals("HH:mm", status24NoSec.get("clockFormat"));
        assertEquals("Asia/Shanghai", status24NoSec.get("timeZone"));
        assertEquals(EXPECTED_STATUS_KEYS, status24NoSec.keySet());
        assertTrue(((String) status24NoSec.get("sysTime")).matches("^\\d{2}:\\d{2}$"));

        timerService.configureClock("UTC", TimerService.ClockFormatPreset.H12_WITH_SECONDS.getPattern());
        Map<String, Object> status12Sec = timerService.status();
        assertEquals("hh:mm:ss a", status12Sec.get("clockFormat"));
        assertEquals("UTC", status12Sec.get("timeZone"));
        assertEquals(EXPECTED_STATUS_KEYS, status12Sec.keySet());
        assertTrue(((String) status12Sec.get("sysTime")).matches("^\\d{2}:\\d{2}:\\d{2} (AM|PM)$"));

        timerService.configureClock(null, TimerService.ClockFormatPreset.DATE_TIME_NO_SECONDS.getPattern());
        Map<String, Object> statusDateTime = timerService.status();
        assertEquals("yyyy-MM-dd HH:mm", statusDateTime.get("clockFormat"));
        assertEquals("UTC", statusDateTime.get("timeZone"));
        assertTrue(((String) statusDateTime.get("sysTime")).matches("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}$"));
    }

    @Test
    void configureClockRejectsInvalidFormatAndTimeZone() {
        assertThrows(IllegalArgumentException.class,
                () -> timerService.configureClock("Asia/Shanghai", "invalid-pattern-QQQQQ"));
        assertThrows(IllegalArgumentException.class,
                () -> timerService.configureClock("Mars/Olympus_Mons", "HH:mm"));
    }

    @Test
    void applyConfiguredDefaultsUsesConfiguredFormatOrDefaultsToH24WithSeconds() {
        AppProperties customProps = new AppProperties();
        customProps.getTimer().setTimeZone("Asia/Tokyo");
        customProps.getTimer().setFormat("YYYY-MM-DD HH:mm");
        TimerService customService = new TimerService(broadcaster, customProps);
        try {
            customService.applyConfiguredDefaults();
            Map<String, Object> status = customService.status();
            assertEquals("yyyy-MM-dd HH:mm", status.get("clockFormat"));
            assertEquals("Asia/Tokyo", status.get("timeZone"));
            assertEquals(EXPECTED_STATUS_KEYS, status.keySet());
        } finally {
            customService.destroy();
        }

        AppProperties blankProps = new AppProperties();
        blankProps.getTimer().setFormat("   ");
        TimerService blankService = new TimerService(broadcaster, blankProps);
        try {
            blankService.applyConfiguredDefaults();
            assertEquals("HH:mm:ss", blankService.status().get("clockFormat"));
        } finally {
            blankService.destroy();
        }
    }
}
