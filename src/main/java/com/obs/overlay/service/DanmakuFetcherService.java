package com.obs.overlay.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.obs.overlay.config.AppProperties;
import com.obs.overlay.service.danmaku.BilibiliDanmakuClient;
import com.obs.overlay.service.danmaku.DanmakuClient;
import com.obs.overlay.service.danmaku.DanmakuListener;
import com.obs.overlay.service.danmaku.DanmakuMessage;
import com.obs.overlay.service.danmaku.DouyuDanmakuClient;
import com.obs.overlay.service.danmaku.MockDanmakuClient;
import com.obs.overlay.websocket.MessageBroadcaster;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 直播弹幕抓取、过滤与跨模块联动引擎（PRD §2.2 & §3.2）。
 *
 * <p>核心能力：
 * <ol>
 *   <li>多平台协议抽象与连接管理：基于 {@link DanmakuClient} 适配器模式支持 B 站/斗鱼/Mock 及自定义扩展，支持动态换房与断线指数退避自动重连。</li>
 *   <li>过滤与防刷屏：支持屏蔽词动态增删、同用户高频滑动窗口节流、按粉丝勋章等级（{@code badgeLevel}）筛选。</li>
 *   <li>事件广播：通过 {@link MessageBroadcaster} 推送严格符合协议的 {@code DANMAKU_MESSAGE} 事件。</li>
 *   <li>跨模块联动：自动转发普通弹幕至 {@link PkEngineService#onDanmaku(String)}，并按配置规则调用 {@link TimerService#adjustSeconds(int)}。</li>
 * </ol>
 */
@Service
public class DanmakuFetcherService {

    private static final Logger log = LoggerFactory.getLogger(DanmakuFetcherService.class);

    public static final long DEFAULT_SPAM_WINDOW_MILLIS = 5_000L;
    public static final int DEFAULT_SPAM_MAX_MESSAGES = 3;
    public static final long DEFAULT_RECONNECT_INITIAL_DELAY_MILLIS = 2_000L;
    public static final long DEFAULT_RECONNECT_MAX_DELAY_MILLIS = 60_000L;
    public static final long DEFAULT_MOCK_STREAM_INTERVAL_MILLIS = 2_000L;

    private static final int SPAM_MAP_PRUNE_THRESHOLD = 2_000;

    private static final List<DanmakuMessage> MOCK_SAMPLES = List.of(
            new DanmakuMessage("10086", "主播小迷弟", "", "666 这一波操作太强了！", "高能", 20, false),
            new DanmakuMessage("10087", "夜猫子观众", "", "前排围观，今天播什么呀", "星尘", 8, false),
            new DanmakuMessage("10088", "榜一大哥", "", "投喂 火箭 x1", "舰长", 30, true),
            new DanmakuMessage("10089", "弹幕气氛组", "", "哈哈哈笑死我了", "铁粉", 12, false),
            new DanmakuMessage("10090", "路人甲", "", "打卡报道！", "", 1, false)
    );

    private final MessageBroadcaster broadcaster;
    private final PkEngineService pkEngineService;
    private final TimerService timerService;
    private final Clock clock;
    private AppProperties initialProperties;

    private final Map<String, DanmakuClient> clientsByPlatform = new ConcurrentHashMap<>();
    private final Map<String, String> platformAliases = new ConcurrentHashMap<>();

    private final ReentrantLock connectionLock = new ReentrantLock();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "danmaku-fetcher-scheduler");
        thread.setDaemon(true);
        return thread;
    });

    // Connection state
    private volatile String platform = "mock";
    private volatile String roomId = "";
    private volatile String realRoomId = "";
    /** 可选：平台浏览器 Cookie 凭证（如 B 站 buvid3 / SESSDATA，严禁落明文日志）。 */
    private volatile String cookie = "";
    private volatile DanmakuClient activeClient;
    private volatile boolean connected = false;
    private volatile boolean connecting = false;
    private volatile boolean autoReconnectEnabled = true;
    private volatile long reconnectInitialDelayMillis = DEFAULT_RECONNECT_INITIAL_DELAY_MILLIS;
    private volatile long reconnectMaxDelayMillis = DEFAULT_RECONNECT_MAX_DELAY_MILLIS;
    private volatile String lastError = "";
    private final AtomicLong connectionGeneration = new AtomicLong(0);
    private final AtomicInteger reconnectAttempts = new AtomicInteger(0);
    private volatile ScheduledFuture<?> reconnectTask;
    private volatile ScheduledFuture<?> mockStreamTask;
    private final AtomicLong mockSequence = new AtomicLong(1);

    // Filter state
    private final CopyOnWriteArrayList<String> blockedWords = new CopyOnWriteArrayList<>();
    private volatile boolean filterSpam = true;
    private volatile long spamWindowMillis = DEFAULT_SPAM_WINDOW_MILLIS;
    private volatile int spamMaxMessages = DEFAULT_SPAM_MAX_MESSAGES;
    private volatile boolean minimumBadgeEnabled = false;
    private volatile int minimumBadgeLevel = 0;
    private final ConcurrentHashMap<String, Deque<Long>> userMessageTimestamps = new ConcurrentHashMap<>();

    // Cross-module linkage state
    private volatile boolean pkForwardingEnabled = true;
    private volatile boolean timerLinkageEnabled = true;
    private volatile int giftTimerDeltaSeconds = 0;
    private final Map<String, Integer> keywordTimerRules = new LinkedHashMap<>();
    private final Object linkageRuleLock = new Object();

    // Runtime metrics
    private final AtomicLong receivedCount = new AtomicLong(0);
    private final AtomicLong broadcastCount = new AtomicLong(0);
    private final AtomicLong filteredBlockedWordCount = new AtomicLong(0);
    private final AtomicLong filteredSpamCount = new AtomicLong(0);
    private final AtomicLong filteredBadgeCount = new AtomicLong(0);

    public DanmakuFetcherService(MessageBroadcaster broadcaster,
                                 PkEngineService pkEngineService,
                                 TimerService timerService) {
        this(broadcaster, pkEngineService, timerService, null, defaultClients(), Clock.systemUTC());
    }

    @Autowired
    public DanmakuFetcherService(MessageBroadcaster broadcaster,
                                 PkEngineService pkEngineService,
                                 TimerService timerService,
                                 AppProperties properties,
                                 List<DanmakuClient> clients) {
        this(broadcaster, pkEngineService, timerService, properties, clients, Clock.systemUTC());
    }

    DanmakuFetcherService(MessageBroadcaster broadcaster,
                          PkEngineService pkEngineService,
                          TimerService timerService,
                          AppProperties properties,
                          List<DanmakuClient> clients,
                          Clock clock) {
        this.broadcaster = broadcaster;
        this.pkEngineService = pkEngineService;
        this.timerService = timerService;
        this.initialProperties = properties;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        if (clients != null) {
            for (DanmakuClient client : clients) {
                registerClient(client);
            }
        }
    }

    private static List<DanmakuClient> defaultClients() {
        ObjectMapper mapper = new ObjectMapper();
        return List.of(
                new MockDanmakuClient(),
                new BilibiliDanmakuClient(mapper),
                new DouyuDanmakuClient()
        );
    }

    @PostConstruct
    void applyConfiguredDefaults() {
        if (initialProperties == null) {
            return;
        }
        AppProperties.Danmaku config = initialProperties.getDanmaku();
        if (config.getPlatform() != null && !config.getPlatform().isBlank()) {
            String resolved = resolveCanonicalPlatform(config.getPlatform());
            if (resolved != null) {
                this.platform = resolved;
            }
        }
        this.roomId = config.getRoomId() == null ? "" : config.getRoomId().trim();
        this.realRoomId = this.roomId;
        if (config.getCookie() != null && !config.getCookie().isBlank()) {
            setCookie(config.getCookie());
        }
        DanmakuClient douyuClient = clientsByPlatform.get("douyu");
        if (douyuClient instanceof DouyuDanmakuClient douyu) {
            douyu.setEndpoint(config.getDouyuHost(), config.getDouyuPort());
        }
        setBlockedWords(config.getBlockedWords());
        setFilterSpam(config.isFilterSpam());
        setSpamThrottle(config.getSpamWindowMillis(), config.getSpamMaxMessages());
        setMinimumBadgeFilter(config.isMinimumBadgeEnabled(), config.getMinimumBadgeLevel());
        setReconnectBackoff(config.getReconnectInitialDelayMillis(), config.getReconnectMaxDelayMillis());
        configureLinkage(
                config.isPkForwardingEnabled(),
                config.isTimerLinkageEnabled(),
                config.getGiftTimerDeltaSeconds(),
                config.getKeywordTimerRules()
        );

        if (config.isAutoConnect() && (!this.roomId.isBlank() || "mock".equals(this.platform))) {
            try {
                connect(this.platform, this.roomId);
            } catch (Exception exception) {
                log.warn("[DanmakuFetcher] Auto-connect failed on startup: {}", exception.getMessage());
            }
        }
    }

    // -------------------------------------------------------------------------
    // 1. 平台适配器注册、连接、动态换房与断线重连
    // -------------------------------------------------------------------------

    /** 动态注册一个直播平台弹幕适配器。 */
    public void registerClient(DanmakuClient client) {
        if (client == null || client.platform() == null || client.platform().isBlank()) {
            throw new IllegalArgumentException("DanmakuClient and its platform name must not be blank");
        }
        String canonical = normalizeKey(client.platform());
        clientsByPlatform.put(canonical, client);
        platformAliases.put(canonical, canonical);
        if (!this.cookie.isEmpty()) {
            client.setCookie(this.cookie);
        }
        if (client.aliases() != null) {
            for (String alias : client.aliases()) {
                if (alias != null && !alias.isBlank()) {
                    platformAliases.put(normalizeKey(alias), canonical);
                }
            }
        }
    }

    /** 返回当前已支持的所有平台标准名。 */
    public List<String> getSupportedPlatforms() {
        List<String> platforms = new ArrayList<>(clientsByPlatform.keySet());
        Collections.sort(platforms);
        return Collections.unmodifiableList(platforms);
    }

    /**
     * 连接到指定平台与直播间；若已有活跃连接，会自动断开旧连接并切换到新房间。
     */
    public void connect(String targetPlatform, String targetRoomId) {
        String effectivePlatform = (targetPlatform == null || targetPlatform.isBlank())
                ? this.platform
                : targetPlatform;
        String canonical = resolveCanonicalPlatform(effectivePlatform);
        if (canonical == null) {
            throw new IllegalArgumentException("Unsupported danmaku platform: " + effectivePlatform
                    + " (supported: " + getSupportedPlatforms() + ")");
        }

        String normalizedRoomId = targetRoomId == null ? "" : targetRoomId.trim();
        if (!"mock".equals(canonical) && normalizedRoomId.isEmpty()) {
            throw new IllegalArgumentException("roomId is required for platform " + canonical);
        }
        if ("mock".equals(canonical) && normalizedRoomId.isEmpty()) {
            normalizedRoomId = "mock-room";
        }

        DanmakuClient nextClient = clientsByPlatform.get(canonical);
        long generation;
        connectionLock.lock();
        try {
            cancelReconnectLocked();
            disconnectActiveClientLocked();

            generation = connectionGeneration.incrementAndGet();
            this.platform = canonical;
            this.roomId = normalizedRoomId;
            this.realRoomId = normalizedRoomId;
            this.activeClient = nextClient;
            this.connected = false;
            this.connecting = true;
            this.lastError = "";
            this.reconnectAttempts.set(0);
        } finally {
            connectionLock.unlock();
        }

        openClientConnection(generation, nextClient, canonical, normalizedRoomId);
    }

    /**
     * 热更新平台浏览器 Cookie 凭证（如 B 站含 {@code buvid3} / {@code SESSDATA} 的 Cookie，非推流密钥）。
     * 严禁在日志中打印明文 Cookie。
     */
    public void setCookie(String rawCookie) {
        String normalized = rawCookie == null ? "" : rawCookie.trim();
        this.cookie = normalized;
        for (DanmakuClient client : clientsByPlatform.values()) {
            client.setCookie(normalized);
        }
        log.info("[DanmakuFetcher] Credential cookie updated ({})", buildCookieHint(normalized));
    }

    /** 清除已配置的认证凭证。 */
    public void clearCookie() {
        setCookie("");
    }

    public boolean hasCookie() {
        return !this.cookie.isEmpty();
    }

    public String getCookieHint() {
        return buildCookieHint(this.cookie);
    }

    private static String buildCookieHint(String rawCookie) {
        if (rawCookie == null || rawCookie.isBlank()) {
            return "未配置";
        }
        boolean hasSessdata = !BilibiliDanmakuClient.extractCookieValue(rawCookie, "SESSDATA").isEmpty();
        boolean hasBuvid3 = !BilibiliDanmakuClient.extractCookieValue(rawCookie, "buvid3").isEmpty();
        boolean hasUid = BilibiliDanmakuClient.extractUidFromCookie(rawCookie) > 0;
        List<String> parts = new ArrayList<>();
        if (hasBuvid3) {
            parts.add("buvid3");
        }
        if (hasSessdata) {
            parts.add("SESSDATA");
        }
        if (hasUid) {
            parts.add("DedeUserID");
        }
        return parts.isEmpty() ? "已配置（自定义 Cookie）" : ("已配置（含 " + String.join(" / ", parts) + "）");
    }

    /** 在当前平台下动态更换房间号并重连。 */
    public void switchRoom(String newRoomId) {
        connect(this.platform, newRoomId);
    }

    /** 主动断开连接并停止自动重连。 */
    public void disconnect() {
        connectionLock.lock();
        try {
            connectionGeneration.incrementAndGet();
            cancelReconnectLocked();
            disconnectActiveClientLocked();
            this.connected = false;
            this.connecting = false;
            this.lastError = "";
            this.reconnectAttempts.set(0);
        } finally {
            connectionLock.unlock();
        }
        log.info("[DanmakuFetcher] Disconnected manually.");
    }

    private void openClientConnection(long generation, DanmakuClient client,
                                      String targetPlatform, String targetRoomId) {
        DanmakuListener listener = new GenerationAwareListener(generation);
        try {
            client.connect(targetRoomId, listener);
        } catch (IllegalArgumentException invalidArgument) {
            connectionLock.lock();
            try {
                if (generation == connectionGeneration.get()) {
                    this.connecting = false;
                    this.connected = false;
                    this.lastError = invalidArgument.getMessage();
                }
            } finally {
                connectionLock.unlock();
            }
            throw invalidArgument;
        } catch (RuntimeException exception) {
            connectionLock.lock();
            try {
                if (generation == connectionGeneration.get()) {
                    this.connecting = false;
                    this.connected = false;
                    this.lastError = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
                    scheduleReconnectLocked(generation, targetPlatform, targetRoomId, this.lastError);
                }
            } finally {
                connectionLock.unlock();
            }
        }
    }

    private void disconnectActiveClientLocked() {
        DanmakuClient previous = this.activeClient;
        this.activeClient = null;
        if (previous != null) {
            try {
                previous.disconnect();
            } catch (Exception exception) {
                log.debug("[DanmakuFetcher] Error while disconnecting previous client: {}", exception.getMessage());
            }
        }
    }

    private void scheduleReconnectLocked(long generation, String targetPlatform, String targetRoomId, String reason) {
        if (!autoReconnectEnabled || generation != connectionGeneration.get()) {
            return;
        }
        cancelReconnectLocked();

        int attempt = reconnectAttempts.incrementAndGet();
        long delayMillis = computeBackoffDelay(attempt);
        this.connecting = true;
        log.warn("[DanmakuFetcher] Connection lost ({}/{}): {}. Reconnecting in {}ms (attempt #{})",
                targetPlatform, targetRoomId, reason, delayMillis, attempt);

        reconnectTask = scheduler.schedule(() -> attemptReconnect(generation, targetPlatform, targetRoomId),
                delayMillis, TimeUnit.MILLISECONDS);
    }

    private void attemptReconnect(long generation, String targetPlatform, String targetRoomId) {
        DanmakuClient client;
        connectionLock.lock();
        try {
            if (generation != connectionGeneration.get() || !autoReconnectEnabled) {
                return;
            }
            client = clientsByPlatform.get(targetPlatform);
            if (client == null) {
                this.connecting = false;
                return;
            }
            this.activeClient = client;
            this.connecting = true;
        } finally {
            connectionLock.unlock();
        }
        log.info("[DanmakuFetcher] Attempting reconnect to {}/{}...", targetPlatform, targetRoomId);
        openClientConnection(generation, client, targetPlatform, targetRoomId);
    }

    private long computeBackoffDelay(int attempt) {
        int shift = Math.min(Math.max(0, attempt - 1), 20);
        long multiplier = 1L << shift;//二进制左移，极速算出
        long initial = Math.max(10L, reconnectInitialDelayMillis);
        long max = Math.max(initial, reconnectMaxDelayMillis);
        if (initial > max / multiplier) {
            return max;
        }
        return Math.min(max, initial * multiplier);
    }

    private void cancelReconnectLocked() {
        ScheduledFuture<?> current = this.reconnectTask;
        this.reconnectTask = null;
        if (current != null) {
            current.cancel(false);
        }
    }

    public void setAutoReconnectEnabled(boolean autoReconnectEnabled) {
        this.autoReconnectEnabled = autoReconnectEnabled;
        if (!autoReconnectEnabled) {
            connectionLock.lock();
            try {
                cancelReconnectLocked();
            } finally {
                connectionLock.unlock();
            }
        }
    }

    public void setReconnectBackoff(long initialDelayMillis, long maxDelayMillis) {
        if (initialDelayMillis <= 0 || maxDelayMillis < initialDelayMillis) {
            throw new IllegalArgumentException("reconnectInitialDelayMillis must be > 0 and <= reconnectMaxDelayMillis");
        }
        this.reconnectInitialDelayMillis = initialDelayMillis;
        this.reconnectMaxDelayMillis = maxDelayMillis;
    }

    // -------------------------------------------------------------------------
    // 2. 本地模拟弹幕（Mock）方法
    // -------------------------------------------------------------------------

    /** 发送一条本地模拟弹幕，完整经过过滤、广播与跨模块联动管线。 */
    public boolean sendMockDanmaku(DanmakuMessage message) {
        if (message == null) {
            throw new IllegalArgumentException("DanmakuMessage must not be null");
        }
        return handleIncomingDanmaku(message);
    }

    /** 快速发送一条普通文本模拟弹幕。 */
    public boolean sendMockDanmaku(String content) {
        long seq = mockSequence.getAndIncrement();
        return sendMockDanmaku(new DanmakuMessage(
                "mock-" + seq,
                "测试观众" + seq,
                "",
                content,
                "粉丝",
                10,
                false
        ));
    }

    /** 快速发送指定昵称与礼物标记的模拟弹幕。 */
    public boolean sendMockDanmaku(String username, String content, boolean isGift) {
        long seq = mockSequence.getAndIncrement();
        String safeUser = (username == null || username.isBlank()) ? ("测试观众" + seq) : username.trim();
        return sendMockDanmaku(new DanmakuMessage(
                "mock-" + seq,
                safeUser,
                "",
                content,
                isGift ? "高能" : "粉丝",
                isGift ? 20 : 10,
                isGift
        ));
    }

    /** 按完整协议字段构造规范化的模拟弹幕对象。 */
    public DanmakuMessage createMockDanmaku(String userId, String username, String userAvatar,
                                            String content, String badgeName, int badgeLevel, boolean isGift) {
        long seq = mockSequence.getAndIncrement();
        String effectiveUserId = (userId == null || userId.isBlank()) ? ("mock-" + seq) : userId.trim();
        String effectiveUsername = (username == null || username.isBlank()) ? ("测试观众" + seq) : username.trim();
        String effectiveContent = (content == null || content.isBlank())
                ? (isGift ? "投喂 火箭 x1" : "666 这一波太强了")
                : content;
        return new DanmakuMessage(
                effectiveUserId,
                effectiveUsername,
                userAvatar == null ? "" : userAvatar,
                effectiveContent,
                badgeName == null ? "" : badgeName,
                badgeLevel,
                isGift
        );
    }

    /** 按完整协议字段发送模拟弹幕。 */
    public boolean sendMockDanmaku(String userId, String username, String userAvatar,
                                   String content, String badgeName, int badgeLevel, boolean isGift) {
        return sendMockDanmaku(createMockDanmaku(
                userId, username, userAvatar, content, badgeName, badgeLevel, isGift));
    }

    /** 构造一条随机模拟弹幕/礼物。 */
    public DanmakuMessage createRandomMockDanmaku() {
        DanmakuMessage template = MOCK_SAMPLES.get(ThreadLocalRandom.current().nextInt(MOCK_SAMPLES.size()));
        long seq = mockSequence.getAndIncrement();
        return new DanmakuMessage(
                template.userId() + "-" + seq,
                template.username(),
                template.userAvatar(),
                template.content(),
                template.badgeName(),
                template.badgeLevel(),
                template.isGift()
        );
    }

    /** 随机发送一条模拟弹幕/礼物（供未开播时预览效果）。 */
    public DanmakuMessage sendRandomMockDanmaku() {
        DanmakuMessage generated = createRandomMockDanmaku();
        handleIncomingDanmaku(generated);
        return generated;
    }

    /** 开启定时本地模拟弹幕流（未开播联调预览用）。 */
    public synchronized void startMockStream(long intervalMillis) {
        if (intervalMillis < 200) {
            throw new IllegalArgumentException("intervalMillis must be >= 200");
        }
        stopMockStream();
        mockStreamTask = scheduler.scheduleAtFixedRate(() -> {
            try {
                sendRandomMockDanmaku();
            } catch (Exception exception) {
                log.debug("[DanmakuFetcher] Mock stream error: {}", exception.getMessage());
            }
        }, 0, intervalMillis, TimeUnit.MILLISECONDS);
        log.info("[DanmakuFetcher] Mock danmaku stream started (interval={}ms)", intervalMillis);
    }

    /** 停止定时本地模拟弹幕流。 */
    public synchronized void stopMockStream() {
        ScheduledFuture<?> current = this.mockStreamTask;
        this.mockStreamTask = null;
        if (current != null) {
            current.cancel(false);
        }
    }

    public boolean isMockStreamRunning() {
        ScheduledFuture<?> current = this.mockStreamTask;
        return current != null && !current.isCancelled() && !current.isDone();
    }

    // -------------------------------------------------------------------------
    // 3. 弹幕过滤、防刷屏、事件广播与跨模块联动管线
    // -------------------------------------------------------------------------

    /**
     * 核心弹幕处理管线：过滤 → 广播 {@code DANMAKU_MESSAGE} → 联动 PK 引擎 & 计时器。
     *
     * @return {@code true} 表示通过过滤并成功广播，{@code false} 表示被过滤拦截
     */
    public boolean handleIncomingDanmaku(DanmakuMessage message) {
        if (message == null) {
            return false;
        }
        if (!message.isGift() && message.content().isBlank()) {
            return false;
        }

        receivedCount.incrementAndGet();

        // 1. 屏蔽词过滤
        if (containsBlockedWord(message.content())) {
            filteredBlockedWordCount.incrementAndGet();
            log.debug("[DanmakuFetcher] Dropped message from {} due to blocked word", message.username());
            return false;
        }

        // 2. 粉丝勋章 / 用户等级阈值过滤（礼物事件默认免过滤，确保高能展示与联动）
        if (minimumBadgeEnabled && !message.isGift() && message.badgeLevel() < minimumBadgeLevel) {
            filteredBadgeCount.incrementAndGet();
            log.debug("[DanmakuFetcher] Dropped message from {} due to badgeLevel {} < {}",
                    message.username(), message.badgeLevel(), minimumBadgeLevel);
            return false;
        }

        // 3. 同用户高频刷屏节流（礼物连击免节流）
        if (filterSpam && !message.isGift() && isRateLimited(message)) {
            filteredSpamCount.incrementAndGet();
            log.debug("[DanmakuFetcher] Throttled spam message from user {}", spamBucketKey(message));
            return false;
        }

        // 4. 严格按 PRD §3.2 广播 DANMAKU_MESSAGE 事件
        broadcaster.broadcast("DANMAKU_MESSAGE", message.toEventData());
        broadcastCount.incrementAndGet();

        // 5. 跨模块联动
        triggerCrossModuleLinkage(message);
        return true;
    }

    private boolean containsBlockedWord(String content) {
        if (content == null || content.isEmpty() || blockedWords.isEmpty()) {
            return false;
        }
        String lowerContent = content.toLowerCase(Locale.ROOT);
        for (String word : blockedWords) {
            if (!word.isEmpty() && lowerContent.contains(word.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private boolean isRateLimited(DanmakuMessage message) {
        long windowMs = this.spamWindowMillis;
        int maxMessages = this.spamMaxMessages;
        if (windowMs <= 0 || maxMessages <= 0) {
            return false;
        }

        long now = clock.millis();
        long cutoff = now - windowMs;
        String key = spamBucketKey(message);

        Deque<Long> timestamps = userMessageTimestamps.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        boolean throttled;
        synchronized (timestamps) {
            while (!timestamps.isEmpty() && timestamps.peekFirst() <= cutoff) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= maxMessages) {
                throttled = true;
            } else {
                timestamps.addLast(now);
                throttled = false;
            }
        }

        if (userMessageTimestamps.size() > SPAM_MAP_PRUNE_THRESHOLD) {
            pruneIdleSpamBuckets(cutoff);
        }
        return throttled;
    }

    private void pruneIdleSpamBuckets(long cutoff) {
        for (Map.Entry<String, Deque<Long>> entry : userMessageTimestamps.entrySet()) {
            Deque<Long> deque = entry.getValue();
            boolean empty;
            synchronized (deque) {
                while (!deque.isEmpty() && deque.peekFirst() <= cutoff) {
                    deque.pollFirst();
                }
                empty = deque.isEmpty();
            }
            if (empty) {
                userMessageTimestamps.remove(entry.getKey(), deque);
            }
        }
    }

    private static String spamBucketKey(DanmakuMessage message) {
        if (!message.userId().isEmpty()) {
            return "uid:" + message.userId();
        }
        return "name:" + message.username();
    }

    private void triggerCrossModuleLinkage(DanmakuMessage message) {
        // 5.1 转发普通弹幕至 PK 引擎（附带用户名与粉丝牌用于投票播报）
        if (pkForwardingEnabled && pkEngineService != null && !message.isGift()) {
            try {
                pkEngineService.onDanmaku(
                        message.content(),
                        message.username(),
                        message.userId(),
                        message.badgeName(),
                        message.badgeLevel()
                );
            } catch (Exception exception) {
                log.warn("[DanmakuFetcher] Failed to forward danmaku to PkEngineService: {}", exception.getMessage());
            }
        }

        // 5.2 触发弹幕 / 礼物加减时规则
        if (timerLinkageEnabled && timerService != null) {
            int totalDelta = computeTimerAdjustmentDelta(message);
            if (totalDelta != 0) {
                try {
                    timerService.adjustSeconds(totalDelta);
                    log.debug("[DanmakuFetcher] Adjusted timer by {}s from message '{}'", totalDelta, message.content());
                } catch (Exception exception) {
                    log.warn("[DanmakuFetcher] Failed to adjust timer: {}", exception.getMessage());
                }
            }
        }
    }

    private int computeTimerAdjustmentDelta(DanmakuMessage message) {
        int totalDelta = 0;
        if (message.isGift() && giftTimerDeltaSeconds != 0) {
            totalDelta += giftTimerDeltaSeconds;
        }
        Map<String, Integer> rulesSnapshot;
        synchronized (linkageRuleLock) {
            if (keywordTimerRules.isEmpty()) {
                return totalDelta;
            }
            rulesSnapshot = new LinkedHashMap<>(keywordTimerRules);
        }
        String lowerContent = message.content().toLowerCase(Locale.ROOT);
        for (Map.Entry<String, Integer> entry : rulesSnapshot.entrySet()) {
            String keyword = entry.getKey();
            Integer delta = entry.getValue();
            if (keyword != null && !keyword.isBlank() && delta != null && delta != 0
                    && lowerContent.contains(keyword.toLowerCase(Locale.ROOT))) {
                totalDelta += delta;
            }
        }
        return totalDelta;
    }

    // -------------------------------------------------------------------------
    // 4. 过滤规则与联动规则动态配置接口
    // -------------------------------------------------------------------------

    /** 动态添加屏蔽词（忽略空白与重复项）。 */
    public boolean addBlockedWord(String word) {
        if (word == null || word.isBlank()) {
            throw new IllegalArgumentException("Blocked word must not be blank");
        }
        String normalized = word.trim();
        for (String existing : blockedWords) {
            if (existing.equalsIgnoreCase(normalized)) {
                return false;
            }
        }
        blockedWords.add(normalized);
        return true;
    }

    /** 动态移除屏蔽词（忽略大小写）。 */
    public boolean removeBlockedWord(String word) {
        if (word == null || word.isBlank()) {
            return false;
        }
        String target = word.trim();
        return blockedWords.removeIf(existing -> existing.equalsIgnoreCase(target));
    }

    /** 整体替换屏蔽词列表。 */
    public void setBlockedWords(Collection<String> words) {
        Set<String> deduped = new LinkedHashSet<>();
        Set<String> seenLower = new LinkedHashSet<>();
        if (words != null) {
            for (String word : words) {
                if (word != null && !word.isBlank()) {
                    String trimmed = word.trim();
                    String lower = trimmed.toLowerCase(Locale.ROOT);
                    if (seenLower.add(lower)) {
                        deduped.add(trimmed);
                    }//过滤弹幕时本来就是忽略大小写的
                }
            }
        }
        blockedWords.clear();
        blockedWords.addAll(deduped);
    }

    public List<String> getBlockedWords() {
        return List.copyOf(blockedWords);
    }

    public void setFilterSpam(boolean filterSpam) {
        this.filterSpam = filterSpam;
    }

    public void setSpamThrottle(long windowMillis, int maxMessages) {
        if (windowMillis <= 0) {
            throw new IllegalArgumentException("spamWindowMillis must be > 0");
        }
        if (maxMessages <= 0) {
            throw new IllegalArgumentException("spamMaxMessages must be > 0");
        }
        this.spamWindowMillis = windowMillis;
        this.spamMaxMessages = maxMessages;
    }

    public void setMinimumBadgeFilter(boolean enabled, int minimumLevel) {
        if (minimumLevel < 0) {
            throw new IllegalArgumentException("minimumBadgeLevel must be >= 0");
        }
        this.minimumBadgeEnabled = enabled;
        this.minimumBadgeLevel = minimumLevel;
    }

    /** 批量更新过滤配置（仅更新非 null 参数，要不然就炸了）。 */
    public void configureFilters(Collection<String> blockedWords,
                                 Boolean filterSpam,
                                 Long spamWindowMillis,
                                 Integer spamMaxMessages,
                                 Boolean minimumBadgeEnabled,
                                 Integer minimumBadgeLevel) {
        if (blockedWords != null) {
            setBlockedWords(blockedWords);
        }
        if (filterSpam != null) {
            this.filterSpam = filterSpam;
        }
        if (spamWindowMillis != null || spamMaxMessages != null) {
            long nextWindow = spamWindowMillis != null ? spamWindowMillis : this.spamWindowMillis;
            int nextMax = spamMaxMessages != null ? spamMaxMessages : this.spamMaxMessages;
            setSpamThrottle(nextWindow, nextMax);
        }
        if (minimumBadgeEnabled != null || minimumBadgeLevel != null) {
            boolean nextEnabled = minimumBadgeEnabled != null ? minimumBadgeEnabled : this.minimumBadgeEnabled;
            int nextLevel = minimumBadgeLevel != null ? minimumBadgeLevel : this.minimumBadgeLevel;
            setMinimumBadgeFilter(nextEnabled, nextLevel);
        }
    }

    /** 批量更新跨模块联动规则（仅更新非 null 参数）。 */
    public void configureLinkage(Boolean pkForwardingEnabled,
                                 Boolean timerLinkageEnabled,
                                 Integer giftTimerDeltaSeconds,
                                 Map<String, Integer> keywordTimerRules) {
        if (pkForwardingEnabled != null) {
            this.pkForwardingEnabled = pkForwardingEnabled;
        }
        if (timerLinkageEnabled != null) {
            this.timerLinkageEnabled = timerLinkageEnabled;
        }
        if (giftTimerDeltaSeconds != null) {
            this.giftTimerDeltaSeconds = giftTimerDeltaSeconds;
        }
        if (keywordTimerRules != null) {
            synchronized (linkageRuleLock) {
                this.keywordTimerRules.clear();
                for (Map.Entry<String, Integer> entry : keywordTimerRules.entrySet()) {
                    if (entry.getKey() != null && !entry.getKey().isBlank() && entry.getValue() != null) {
                        this.keywordTimerRules.put(entry.getKey().trim(), entry.getValue());
                    }
                }
            }
        }
    }

    public void setGiftTimerDeltaSeconds(int giftTimerDeltaSeconds) {
        this.giftTimerDeltaSeconds = giftTimerDeltaSeconds;
    }

    public void putKeywordTimerRule(String keyword, int deltaSeconds) {
        if (keyword == null || keyword.isBlank()) {
            throw new IllegalArgumentException("keyword must not be blank");
        }
        synchronized (linkageRuleLock) {
            keywordTimerRules.put(keyword.trim(), deltaSeconds);
        }
    }

    public boolean removeKeywordTimerRule(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return false;
        }
        synchronized (linkageRuleLock) {
            return keywordTimerRules.remove(keyword.trim()) != null;
        }
    }

    public Map<String, Integer> getKeywordTimerRules() {
        synchronized (linkageRuleLock) {
            return Collections.unmodifiableMap(new LinkedHashMap<>(keywordTimerRules));
        }
    }

    /** 清空用户刷屏滑动窗口记录（用于重置测试状态）。 */
    public void clearSpamHistory() {
        userMessageTimestamps.clear();
    }

    // -------------------------------------------------------------------------
    // 5. 状态查询与生命周期管理
    // -------------------------------------------------------------------------

    public String getPlatform() {
        return platform;
    }

    public String getRoomId() {
        return roomId;
    }

    public String getRealRoomId() {
        return realRoomId;
    }

    public String getLastError() {
        return lastError;
    }

    public boolean isConnected() {
        return connected;
    }

    public boolean isConnecting() {
        return connecting;
    }

    public Map<String, Object> status() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("platform", platform);
        map.put("roomId", roomId);
        map.put("realRoomId", realRoomId);
        map.put("connected", connected);
        map.put("connecting", connecting);
        map.put("hasCookie", hasCookie());
        map.put("cookieHint", getCookieHint());
        map.put("autoReconnectEnabled", autoReconnectEnabled);
        map.put("reconnectAttempts", reconnectAttempts.get());
        map.put("lastError", lastError);
        map.put("supportedPlatforms", getSupportedPlatforms());
        map.put("mockStreamRunning", isMockStreamRunning());

        map.put("blockedWords", getBlockedWords());
        map.put("filterSpam", filterSpam);
        map.put("spamWindowMillis", spamWindowMillis);
        map.put("spamMaxMessages", spamMaxMessages);
        map.put("minimumBadgeEnabled", minimumBadgeEnabled);
        map.put("minimumBadgeLevel", minimumBadgeLevel);

        map.put("pkForwardingEnabled", pkForwardingEnabled);
        map.put("timerLinkageEnabled", timerLinkageEnabled);
        map.put("giftTimerDeltaSeconds", giftTimerDeltaSeconds);
        map.put("keywordTimerRules", getKeywordTimerRules());

        Map<String, Long> stats = new LinkedHashMap<>();
        stats.put("received", receivedCount.get());
        stats.put("broadcast", broadcastCount.get());
        stats.put("filteredBlockedWord", filteredBlockedWordCount.get());
        stats.put("filteredSpam", filteredSpamCount.get());
        stats.put("filteredBadge", filteredBadgeCount.get());
        map.put("stats", stats);
        return map;
    }

    private String resolveCanonicalPlatform(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return platformAliases.get(normalizeKey(raw));
    }

    private static String normalizeKey(String value) {
        return value.trim().toLowerCase(Locale.ROOT);
    }
    //如果代码部署在土耳其语（Turkish）环境的服务器上，按照土耳其语的规则，大写的 "I" 转小写会变成不带点的 "ı"（U+0131）。

    private final class GenerationAwareListener implements DanmakuListener {
        private final long generation;

        private GenerationAwareListener(long generation) {
            this.generation = generation;
        }

        @Override
        public void onMessage(DanmakuMessage message) {
            if (generation != connectionGeneration.get()) {
                return;
            }
            handleIncomingDanmaku(message);
        }

        @Override
        public void onRoomResolved(String clientPlatform, String inputRoomId, String resolvedId) {
            connectionLock.lock();
            try {
                if (generation != connectionGeneration.get()) {
                    return;
                }
                if (resolvedId != null && !resolvedId.isBlank()) {
                    realRoomId = resolvedId.trim();
                }
            } finally {
                connectionLock.unlock();
            }
        }

        @Override
        public void onConnected(String clientPlatform, String clientRoomId) {
            connectionLock.lock();
            try {
                if (generation != connectionGeneration.get()) {
                    return;
                }
                if (clientRoomId != null && !clientRoomId.isBlank()) {
                    realRoomId = clientRoomId.trim();
                }
                connected = true;
                connecting = false;
                lastError = "";
                reconnectAttempts.set(0);
                cancelReconnectLocked();
            } finally {
                connectionLock.unlock();
            }
            log.info("[DanmakuFetcher] Connected to {}/{} (realRoomId={})", clientPlatform, roomId, realRoomId);
        }

        @Override
        public void onDisconnected(String clientPlatform, String clientRoomId, String reason, boolean shouldReconnect) {
            connectionLock.lock();
            try {
                if (generation != connectionGeneration.get()) {
                    return;
                }
                connected = false;
                connecting = false;
                if (reason != null && !reason.isBlank()) {
                    lastError = reason;
                }
                if (shouldReconnect) {
                    scheduleReconnectLocked(generation, clientPlatform, clientRoomId, reason);
                }
            } finally {
                connectionLock.unlock();
            }
        }

        @Override
        public void onError(String clientPlatform, String clientRoomId, Throwable error) {
            if (generation != connectionGeneration.get()) {
                return;
            }
            String message = error == null ? "Unknown error" : error.getMessage();
            lastError = message == null ? error.getClass().getSimpleName() : message;
            log.warn("[DanmakuFetcher] Error on {}/{}: {}", clientPlatform, clientRoomId, lastError);
        }
    }

    @PreDestroy
    public void destroy() {
        stopMockStream();
        disconnect();
        scheduler.shutdownNow();
    }
}
