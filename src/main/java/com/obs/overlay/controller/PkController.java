package com.obs.overlay.controller;

import com.obs.overlay.service.PkEngineService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * PK 引擎 REST 控制器。
 * 供 Admin Dock（admin.html）调用，用于配置关键词、查询状态、模拟弹幕测试等。
 *
 * <p>基础路径：{@code /api/pk}
 */
@RestController
@RequestMapping("/api/pk")
public class PkController {

    private final PkEngineService pkEngine;

    public PkController(PkEngineService pkEngine) {
        this.pkEngine = pkEngine;
    }

    // -------------------------------------------------------------------------
    // POST /api/pk/configure
    // -------------------------------------------------------------------------

    /**
     * 配置关键词与引擎参数，同时启动（或重启）引擎。
     *
     * <pre>
     * {
     *   "keywordA":      "原神",
     *   "keywordB":      "崩坏",
     *   "windowSeconds": 30,
     *   "thresholdHigh": 20,
     *   "thresholdLow":  3
     * }
     * </pre>
     */
    @PostMapping("/configure")
    public ResponseEntity<Map<String, Object>> configure(@RequestBody Map<String, Object> body) {
        String kA = stringValue(body.get("keywordA"), pkEngine.getKeywordA());
        String kB = stringValue(body.get("keywordB"), pkEngine.getKeywordB());
        long window = toLong(body.get("windowSeconds"), pkEngine.getWindowSeconds());
        int threshHigh = toInt(body.get("thresholdHigh"), pkEngine.getThresholdHigh());
        int threshLow = toInt(body.get("thresholdLow"), pkEngine.getThresholdLow());
        PkEngineService.CountingMode mode = PkEngineService.CountingMode.from(
                stringValue(body.get("mode"), pkEngine.getCountingMode().name()));

        pkEngine.configure(kA, kB, window, threshHigh, threshLow, mode);
        return ResponseEntity.ok(statusPayload());
    }

    // -------------------------------------------------------------------------
    // POST /api/pk/stop
    // -------------------------------------------------------------------------

    /** 停止 PK 引擎，清空统计窗口并重置到 State 3。 */
    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stop() {
        pkEngine.stop();
        pkEngine.resetAndBroadcast();
        return ResponseEntity.ok(statusPayload());
    }

    // -------------------------------------------------------------------------
    // GET /api/pk/status
    // -------------------------------------------------------------------------

    /** 查询引擎当前配置与实时计数快照。 */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        return ResponseEntity.ok(statusPayload());
    }

    // -------------------------------------------------------------------------
    // POST /api/pk/danmaku  (仅用于测试)
    // -------------------------------------------------------------------------

    /**
     * 向引擎注入一条测试弹幕（开发/调试用途，支持附带用户名与粉丝牌）。
     *
     * <pre>{ "text": "原神启动！", "username": "测试观众" }</pre>
     */
    @PostMapping("/danmaku")
    public ResponseEntity<Map<String, Object>> injectDanmaku(@RequestBody Map<String, Object> body) {
        String text = stringValue(body.get("text"), "");
        String username = stringValue(body.get("username"), "测试观众");
        String userId = stringValue(body.get("userId"), "");
        String badgeName = stringValue(body.get("badgeName"), "");
        int badgeLevel = toInt(body.get("badgeLevel"), 0);
        pkEngine.onDanmaku(text, username, userId, badgeName, badgeLevel);
        return ResponseEntity.ok(statusPayload());
    }

    /** Clears counters, restores State 3, and emits a PK_STATE_CHANGE event. */
    @PostMapping("/reset")
    public ResponseEntity<Map<String, Object>> reset() {
        pkEngine.resetAndBroadcast();
        return ResponseEntity.ok(statusPayload());
    }

    /** Sends a selected State 1–5 event for OBS/admin preview testing. */
    @PostMapping("/simulate")
    public ResponseEntity<Map<String, Object>> simulate(@RequestBody Map<String, Object> body) {
        pkEngine.simulateState(toInt(body.get("state"), 0));
        return ResponseEntity.ok(statusPayload());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalidRequest(IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(Map.of("error", exception.getMessage()));
    }

    // -------------------------------------------------------------------------
    // Helper
    // -------------------------------------------------------------------------

    private Map<String, Object> statusPayload() {
        int[] counts = pkEngine.currentCounts();
        int countA = counts[0];
        int countB = counts[1];
        int total  = countA + countB;

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("running",        pkEngine.isRunning());
        map.put("keywordA",       pkEngine.getKeywordA());
        map.put("keywordB",       pkEngine.getKeywordB());
        map.put("mode",           pkEngine.getCountingMode().name());
        map.put("windowSeconds",  pkEngine.getWindowSeconds());
        map.put("thresholdHigh",  pkEngine.getThresholdHigh());
        map.put("thresholdLow",   pkEngine.getThresholdLow());
        map.put("countA",         countA);
        map.put("countB",         countB);
        map.put("ratioA",         total == 0 ? 0.5 : Math.round(countA * 1000.0 / total) / 1000.0);
        map.put("ratioB",         total == 0 ? 0.5 : Math.round(countB * 1000.0 / total) / 1000.0);
        map.put("currentState",   pkEngine.getCurrentState());
        return map;
    }

    private static String stringValue(Object value, String fallback) {
        return value == null ? fallback : value.toString();
    }

    private static long toLong(Object v, long fallback) {
        if (v == null) return fallback;
        if (v instanceof Number n) return n.longValue();
        try { return Long.parseLong(v.toString()); } catch (Exception e) { return fallback; }
    }

    private static int toInt(Object v, int fallback) {
        if (v == null) return fallback;
        if (v instanceof Number n) return n.intValue();
        try { return Integer.parseInt(v.toString()); } catch (Exception e) { return fallback; }
    }
}
