package com.obs.overlay.service;

import com.obs.overlay.config.AppProperties;
import com.obs.overlay.websocket.MessageBroadcaster;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * PK 弹幕互动引擎 —— 5-State 判定核心。
 *
 * <p>核心需求（遵循 PRD §2.3 与 Step 2 指导）：
 * <ul>
 *   <li>支持设置 {@code keywordA} 和 {@code keywordB}。</li>
 *   <li>接收弹幕文本，统计窗口时间内的关键词出现次数。</li>
 *   <li>实现 5 种状态计算逻辑：
 *     <ul>
 *       <li>State 1（A 大胜/绝对优势）：Count(A) - Count(B) ≥ Threshold_high</li>
 *       <li>State 2（A 小胜/微弱领先）：0 &lt; Count(A) - Count(B) &lt; Threshold_high 且大于 Threshold_low</li>
 *       <li>State 3（打平/默认）：Count(A) == Count(B) 或 |Count(A) - Count(B)| ≤ Threshold_low</li>
 *       <li>State 4（B 小胜/微弱领先）：0 &lt; Count(B) - Count(A) &lt; Threshold_high 且大于 Threshold_low</li>
 *       <li>State 5（B 大胜/绝对优势）：Count(B) - Count(A) ≥ Threshold_high</li>
 *     </ul>
 *   </li>
 *   <li>当状态发生改变时，自动调用 {@link MessageBroadcaster} 发送 {@code PK_STATE_CHANGE} 广播事件。</li>
 * </ul>
 */
@Service
public class PkEngineService {

    private static final Logger log = LoggerFactory.getLogger(PkEngineService.class);

    /** 默认统计窗口：30 秒 */
    public static final long DEFAULT_WINDOW_SECONDS = 30;
    /** 默认高阈值（大胜判定差值） */
    public static final int DEFAULT_THRESHOLD_HIGH = 10;
    /** 默认低阈值（平局判定差值范围） */
    public static final int DEFAULT_THRESHOLD_LOW = 2;
    /** 定期状态检测与过期清理调度间隔（毫秒） */
    public static final long EVAL_INTERVAL_MS = 500;

    private final MessageBroadcaster broadcaster;
    private AppProperties initialProperties;

    public enum CountingMode {//公共枚举
        WINDOW, CUMULATIVE;

        public static CountingMode from(String value) {
            if (value == null || value.isBlank()) {
                return WINDOW;
            }
            try {
                return valueOf(value.trim().toUpperCase());
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("mode must be WINDOW or CUMULATIVE");
            }
        }
    }

    /** 状态评估锁，防止并发调用 evaluateState 产生竞态或重复广播 */
    private final Object evalLock = new Object();

    /** 单线程定时调度器，用于定期滑动窗口过期清理与状态评估 */
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "pk-engine-eval");
                t.setDaemon(true);//守护线程
                return t;
            });

    // -------------------------------------------------------------------------
    // 配置参数（volatile 保证多线程可见性）
    // -------------------------------------------------------------------------
    private volatile String keywordA = "";
    private volatile String keywordB = "";
    private volatile long windowMillis = DEFAULT_WINDOW_SECONDS * 1_000;
    private volatile int thresholdHigh = DEFAULT_THRESHOLD_HIGH;
    private volatile int thresholdLow = DEFAULT_THRESHOLD_LOW;
    private volatile CountingMode countingMode = CountingMode.WINDOW;
    private volatile boolean running = false;

    /**
     * 滑动窗口条目：记录关键词归属（true = A, false = B）与时间戳（毫秒）
     */
    private record Hit(boolean isA, long timeMs) {}

    /** 最近一次有效投票弹幕的观众信息（用于前端投票播报自定义展示）。 */
    public record VoteEvent(
            String username,
            String userId,
            String badgeName,
            int badgeLevel,
            String side,
            String keyword,
            int hits,
            int hitsA,
            int hitsB,
            String content,
            long timestamp
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("username", (username == null || username.isBlank()) ? "热心观众" : username.trim());
            map.put("userId", userId == null ? "" : userId);
            map.put("badgeName", badgeName == null ? "" : badgeName);
            map.put("badgeLevel", Math.max(0, badgeLevel));
            map.put("side", side);
            map.put("keyword", keyword);
            map.put("hits", hits);
            map.put("hitsA", hitsA);
            map.put("hitsB", hitsB);
            map.put("content", content == null ? "" : content);
            map.put("timestamp", timestamp);
            return map;
        }
    }

    private final ArrayDeque<Hit> window = new ArrayDeque<>();
    private final ReentrantLock windowLock = new ReentrantLock();

    /** 当前状态，初始为 State 3（平局/默认） */
    private final AtomicInteger currentState = new AtomicInteger(3);
    private volatile int lastBroadcastCountA = 0;
    private volatile int lastBroadcastCountB = 0;
    private volatile ScheduledFuture<?> evalTask;

    public PkEngineService(MessageBroadcaster broadcaster) {
        this.broadcaster = broadcaster;
    }

    @Autowired
    public PkEngineService(MessageBroadcaster broadcaster, AppProperties properties) {
        this(broadcaster);//构造器委托
        this.initialProperties = properties;
    }

    @PostConstruct
    void applyConfiguredDefaults() {
        if (initialProperties == null) {
            return;
        }
        AppProperties.Pk pk = initialProperties.getPk();
        configure(pk.getKeywordA(), pk.getKeywordB(), pk.getWindowSeconds(),
                pk.getThresholdHigh(), pk.getThresholdLow(), CountingMode.from(pk.getMode()));
    }

    // -------------------------------------------------------------------------
    // 关键词与参数配置接口
    // -------------------------------------------------------------------------

    /**
     * 设置关键词 A。
     *
     * @param keywordA 关键词 A
     */
    public synchronized void setKeywordA(String keywordA) {
        this.keywordA = keywordA == null ? "" : keywordA.trim();
        log.info("[PkEngine] keywordA set to: '{}'", this.keywordA);
    }

    /**
     * 设置关键词 B。
     *
     * @param keywordB 关键词 B
     */
    public synchronized void setKeywordB(String keywordB) {
        this.keywordB = keywordB == null ? "" : keywordB.trim();
        log.info("[PkEngine] keywordB set to: '{}'", this.keywordB);
    }

    /**
     * 同时设置关键词 A 和 B。
     *
     * @param keywordA 关键词 A
     * @param keywordB 关键词 B
     */
    public synchronized void setKeywords(String keywordA, String keywordB) {
        this.keywordA = keywordA == null ? "" : keywordA.trim();
        this.keywordB = keywordB == null ? "" : keywordB.trim();
        log.info("[PkEngine] keywords set to: A='{}', B='{}'", this.keywordA, this.keywordB);
    }

    /**
     * 设置统计窗口时长（秒）。若 ≤ 0 则视为全场累计模式。
     */
    public void setWindowSeconds(long windowSeconds) {
        if (windowSeconds <= 0) {
            this.countingMode = CountingMode.CUMULATIVE;
            this.windowMillis = 0;
        } else {
            this.countingMode = CountingMode.WINDOW;
            this.windowMillis = windowSeconds * 1_000;
        }
        log.info("[PkEngine] windowSeconds set to: {}s", windowSeconds);
    }

    /**
     * 设置大胜高阈值。
     */
    public void setThresholdHigh(int thresholdHigh) {
        validateThresholds(thresholdHigh, thresholdLow);
        this.thresholdHigh = thresholdHigh;
        log.info("[PkEngine] thresholdHigh set to: {}", thresholdHigh);
    }

    /**
     * 设置平局低阈值。
     */
    public void setThresholdLow(int thresholdLow) {
        validateThresholds(thresholdHigh, thresholdLow);
        this.thresholdLow = thresholdLow;
        log.info("[PkEngine] thresholdLow set to: {}", thresholdLow);
    }

    /**
     * 完整配置 PK 引擎并启动评估调度。
     *
     * @param keywordA      关键词 A
     * @param keywordB      关键词 B
     * @param windowSeconds 统计时间窗口（秒，若 <= 0 则为全场累计）
     * @param thresholdHigh 大胜阈值
     * @param thresholdLow  平局阈值
     */
    public synchronized void configure(String keywordA, String keywordB,
                                       long windowSeconds, int thresholdHigh, int thresholdLow) {
        configure(keywordA, keywordB, windowSeconds, thresholdHigh, thresholdLow,
                windowSeconds <= 0 ? CountingMode.CUMULATIVE : CountingMode.WINDOW);
    }

    /** Configures the engine with an explicit sliding-window or cumulative mode. */
    public synchronized void configure(String keywordA, String keywordB,
                                       long windowSeconds, int thresholdHigh, int thresholdLow,
                                       CountingMode mode) {
        validateThresholds(thresholdHigh, thresholdLow);
        this.keywordA = keywordA == null ? "" : keywordA.trim();
        this.keywordB = keywordB == null ? "" : keywordB.trim();
        this.countingMode = mode == null ? CountingMode.WINDOW : mode;
        this.windowMillis = this.countingMode == CountingMode.CUMULATIVE
                ? 0 : Math.max(1, windowSeconds) * 1_000;
        this.thresholdHigh = thresholdHigh;
        this.thresholdLow = thresholdLow;

        // 清空历史窗口数据并重置为初始状态 State 3
        reset();

        start();
        publishCurrentState("CONFIG_UPDATED", true);
        log.info("[PkEngine] configured: A='{}', B='{}', mode={}, window={}s, high={}, low={}",
                this.keywordA, this.keywordB, this.countingMode, getWindowSeconds(), thresholdHigh, thresholdLow);
    }

    /**
     * 使用默认阈值与时间窗口进行快速配置并启动。
     */
    public void configure(String keywordA, String keywordB) {
        configure(keywordA, keywordB,
                DEFAULT_WINDOW_SECONDS, DEFAULT_THRESHOLD_HIGH, DEFAULT_THRESHOLD_LOW);
    }

    public void setCountingMode(CountingMode mode) {
        this.countingMode = mode == null ? CountingMode.WINDOW : mode;
        if (this.countingMode == CountingMode.CUMULATIVE) {
            this.windowMillis = 0;
        } else if (this.windowMillis <= 0) {
            this.windowMillis = DEFAULT_WINDOW_SECONDS * 1_000;
        }
    }

    // -------------------------------------------------------------------------
    // 弹幕接收与统计核心
    // -------------------------------------------------------------------------

    /**
     * 接收弹幕文本，统计窗口时间内的关键词出现次数。
     *
     * @param text 弹幕内容文本
     */
    public void onDanmaku(String text) {
        onDanmaku(text, "", "", "", 0);
    }

    /**
     * 接收携带发送者信息的弹幕，驱动 PK 统计并在 {@code PK_STATE_CHANGE} 事件中附带 {@code lastVoter} 供前端播报。
     */
    public void onDanmaku(String text, String username, String userId, String badgeName, int badgeLevel) {
        if (text == null || text.isBlank() || !running) {
            return;
        }

        String ka = this.keywordA;
        String kb = this.keywordB;//设置关键词
        if (ka.isEmpty() && kb.isEmpty()) {
            return;
        }

        int countA = countOccurrences(text, ka);
        int countB = countOccurrences(text, kb);

        if (countA == 0 && countB == 0) {
            return;
        }

        long now = System.currentTimeMillis();
        windowLock.lock();
        try {
            for (int i = 0; i < countA; i++) {
                window.addLast(new Hit(true, now));
            }
            for (int i = 0; i < countB; i++) {
                window.addLast(new Hit(false, now));
            }
        } finally {
            windowLock.unlock();
        }

        String side;
        String matchedKeyword;
        if (countA > 0 && countB > 0) {
            side = "BOTH";
            matchedKeyword = ka + " & " + kb;
        } else if (countA > 0) {
            side = "A";
            matchedKeyword = ka;
        } else {
            side = "B";
            matchedKeyword = kb;
        }
        VoteEvent voter = new VoteEvent(
                username, userId, badgeName, badgeLevel,
                side, matchedKeyword, countA + countB, countA, countB, text, now
        );

        // 弹幕到来时立即触发一次状态判定，确保低延迟更新并附带投票观众信息
        evaluateState(voter);
    }

    /**
     * 接收弹幕文本（别名方法，便于调用）。
     */
    public void receiveDanmaku(String text) {
        onDanmaku(text);
    }

    /**
     * 计算关键词在文本中出现的次数（不区分空串，区分大小写）。
     */
    private int countOccurrences(String text, String keyword) {
        if (text == null || keyword == null || keyword.isEmpty()) {
            return 0;
        }
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(keyword, idx)) != -1) {
            count++;
            idx += keyword.length();
        }
        return count;
    }

    // -------------------------------------------------------------------------
    // 5 种状态计算逻辑
    // -------------------------------------------------------------------------

    /**
     * 计算 5 种状态：
     * <ul>
     *   <li>State 1（A 大胜/绝对优势）：Count(A) - Count(B) ≥ Threshold_high</li>
     *   <li>State 2（A 小胜/微弱领先）：0 &lt; Count(A) - Count(B) &lt; Threshold_high 且差值大于 Threshold_low</li>
     *   <li>State 3（打平/默认/势均力敌）：|Count(A) - Count(B)| ≤ Threshold_low 或 Count(A) == Count(B)</li>
     *   <li>State 4（B 小胜/微弱领先）：0 &lt; Count(B) - Count(A) &lt; Threshold_high 且差值大于 Threshold_low</li>
     *   <li>State 5（B 大胜/绝对优势）：Count(B) - Count(A) ≥ Threshold_high</li>
     * </ul>
     *
     * @param countA 窗口内关键词 A 的次数
     * @param countB 窗口内关键词 B 的次数
     * @return 状态编号 1 ~ 5
     */
    public int computeState(int countA, int countB) {
        int diff = countA - countB;

        // 1. A 绝对优势 / 大胜
        if (diff >= thresholdHigh) {
            return 1;
        }
        // 2. B 绝对优势 / 大胜
        if (-diff >= thresholdHigh) {
            return 5;
        }
        // 3. 平局 / 势均力敌 / 默认
        if (Math.abs(diff) <= thresholdLow) {
            return 3;
        }
        // 4. A 微弱领先 / 小胜
        if (diff > 0) {
            return 2;
        }
        // 5. B 微弱领先 / 小胜
        return 4;
    }

    // -------------------------------------------------------------------------
    // 状态判定与广播机制
    // -------------------------------------------------------------------------

    /**
     * 核心评估方法，由调度器定期或弹幕接收后调用。
     * 计算窗口内计数 → 判定状态 → 当状态或计数改变时广播
     * {@code PK_STATE_CHANGE} 事件。
     */
    public void evaluateState() {
        evaluateState(null);
    }

    private void evaluateState(VoteEvent voter) {
        synchronized (evalLock) {
            try {
                long cutoff = System.currentTimeMillis() - windowMillis;
                int countA;
                int countB;

                windowLock.lock();
                try {
                    purgeExpired(cutoff);
                    int a = 0;
                    int b = 0;
                    for (Hit h : window) {
                        if (h.isA()) {
                            a++;
                        } else {
                            b++;
                        }
                    }
                    countA = a;
                    countB = b;
                } finally {
                    windowLock.unlock();
                }

                int newState = computeState(countA, countB);
                int prevState = currentState.getAndSet(newState);

                boolean countsChanged = countA != lastBroadcastCountA || countB != lastBroadcastCountB;
                if (prevState != newState || countsChanged || voter != null) {
                    log.info("[PkEngine] PK 状态变更: {} → {} (A={}, B={})", prevState, newState, countA, countB);
                    broadcastStateChange(prevState, newState, countA, countB, stateReason(newState), voter);
                }
            } catch (Exception e) {
                log.error("[PkEngine] evaluateState 执行异常", e);
            }
        }
    }

    /**
     * 移除滑动窗口中已过期的记录（调用方持有 windowLock）。
     * 若 windowMillis ≤ 0 则为全场累计模式，不清理历史数据。
     */
    private void purgeExpired(long cutoff) {
        if (windowMillis <= 0) {//防御性判断
            return;
        }
        while (!window.isEmpty() && window.peekFirst().timeMs() < cutoff) {
            window.pollFirst();
        }
    }

    /**
     * 广播 {@code PK_STATE_CHANGE} 事件（严格遵循 PRD §3.2 规范，按需附带 {@code lastVoter}）。
     */
    private void broadcastStateChange(int prevState, int newState, int countA, int countB, String reason) {
        broadcastStateChange(prevState, newState, countA, countB, reason, null);
    }

    private void broadcastStateChange(int prevState, int newState, int countA, int countB,
                                      String reason, VoteEvent voter) {
        int total = countA + countB;
        double ratioA = total == 0 ? 0.5 : (double) countA / total;
        double ratioB = total == 0 ? 0.5 : (double) countB / total;

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("keywordA", keywordA);
        data.put("keywordB", keywordB);
        data.put("countA", countA);
        data.put("countB", countB);
        data.put("ratioA", Math.round(ratioA * 1000.0) / 1000.0);
        data.put("ratioB", Math.round(ratioB * 1000.0) / 1000.0);
        data.put("currentState", newState);
        data.put("prevState", prevState);
        data.put("reason", reason);
        if (voter != null) {
            data.put("lastVoter", voter.toMap());
        }

        broadcaster.broadcast("PK_STATE_CHANGE", data);
        lastBroadcastCountA = countA;
        lastBroadcastCountB = countB;
    }

    private void publishCurrentState(String reason, boolean force) {
        synchronized (evalLock) {
            int[] counts = currentCounts();
            int state = currentState.get();
            if (force || counts[0] != lastBroadcastCountA || counts[1] != lastBroadcastCountB) {
                broadcastStateChange(state, state, counts[0], counts[1], reason);
            }
        }
    }

    /** Broadcasts a temporary, manually-selected state for overlay testing. */
    public void simulateState(int state) {
        if (state < 1 || state > 5) {
            throw new IllegalArgumentException("state must be between 1 and 5");
        }
        synchronized (evalLock) {
            int previous = currentState.getAndSet(state);
            int[] counts = currentCounts();
            broadcastStateChange(previous, state, counts[0], counts[1], "MANUAL_OVERRIDE");
        }
    }

    private static void validateThresholds(int high, int low) {
        if (high <= 0 || low < 0 || low >= high) {
            throw new IllegalArgumentException("thresholdHigh must be > thresholdLow >= 0");
        }
    }

    /**
     * 状态变更原因描述（参考 PRD §3.2）。
     */
    private static String stateReason(int state) {
        return switch (state) {
            case 1 -> "A_DOMINANT";
            case 2 -> "A_LEADING";
            case 3 -> "TIE_OR_THRESHOLD_MATCH";
            case 4 -> "B_LEADING";
            case 5 -> "B_DOMINANT";
            default -> "UNKNOWN";
        };
    }

    // -------------------------------------------------------------------------
    // 生命周期与状态控制
    // -------------------------------------------------------------------------

    /**
     * 启动或恢复 PK 引擎评估任务。
     */
    public synchronized void start() {
        running = true;
        if (evalTask != null && !evalTask.isCancelled()) {
            evalTask.cancel(false);//如果之前已经启动过定时任务且还没被取消，就先把它停掉，避免出现两个定时任务同时跑的情况。
        }
        evalTask = scheduler.scheduleAtFixedRate(
                this::evaluateState,
                EVAL_INTERVAL_MS, EVAL_INTERVAL_MS, TimeUnit.MILLISECONDS);
        log.info("[PkEngine] started.");
    }

    /**
     * 停止引擎，取消定时调度。
     */
    public synchronized void stop() {
        running = false;
        if (evalTask != null) {
            evalTask.cancel(false);
            evalTask = null;
        }
        log.info("[PkEngine] stopped.");
    }

    /**
     * 重置窗口内所有统计数据及当前状态为 State 3。
     */
    public void reset() {
        windowLock.lock();
        try {
            window.clear();
        } finally {
            windowLock.unlock();
        }
        currentState.set(3);
        lastBroadcastCountA = 0;
        lastBroadcastCountB = 0;
        log.info("[PkEngine] reset.");
    }

    /** Clears counts and publishes the resulting neutral state to overlays. */
    public void resetAndBroadcast() {
        synchronized (evalLock) {
            int previous = currentState.get();
            reset();
            broadcastStateChange(previous, 3, 0, 0, "RESET");
        }
    }

    @PreDestroy
    public void destroy() {
        stop();
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(1, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("[PkEngine] scheduler destroyed.");
    }

    // -------------------------------------------------------------------------
    // 查询接口（供 Controller 与前端使用）
    // -------------------------------------------------------------------------

    public String getKeywordA() {
        return keywordA;
    }

    public String getKeywordB() {
        return keywordB;
    }

    public int getCurrentState() {
        return currentState.get();
    }

    public boolean isRunning() {
        return running;
    }

    public long getWindowSeconds() {
        return windowMillis / 1_000;
    }

    public CountingMode getCountingMode() {
        return countingMode;
    }

    public int getThresholdHigh() {
        return thresholdHigh;
    }

    public int getThresholdLow() {
        return thresholdLow;
    }

    /**
     * 获取当前窗口内各关键词的出现次数快照。
     *
     * @return 长度为 2 的数组，[0] 为 countA，[1] 为 countB
     */
    public int[] currentCounts() {
        long cutoff = System.currentTimeMillis() - windowMillis;
        int a = 0;
        int b = 0;
        windowLock.lock();
        try {
            purgeExpired(cutoff);
            for (Hit h : window) {
                if (h.isA()) {
                    a++;
                } else {
                    b++;
                }
            }
        } finally {
            windowLock.unlock();
        }
        return new int[]{a, b};
    }
}
