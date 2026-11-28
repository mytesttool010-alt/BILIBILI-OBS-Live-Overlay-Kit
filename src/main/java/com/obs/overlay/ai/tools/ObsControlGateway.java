package com.obs.overlay.ai.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.obs.overlay.ai.config.AiProperties;
import com.obs.overlay.controller.OverlayController;
import com.obs.overlay.service.DanmakuFetcherService;
import com.obs.overlay.service.NeteaseMusicService;
import com.obs.overlay.service.NeteaseMusicService.ListenerMode;
import com.obs.overlay.service.PkAssetScannerService;
import com.obs.overlay.service.PkEngineService;
import com.obs.overlay.service.PkEngineService.CountingMode;
import com.obs.overlay.service.TimerService;
import com.obs.overlay.service.TimerService.TimerMode;
import com.obs.overlay.service.danmaku.DanmakuMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * OBS 后端统一操作网关：
 * <ul>
 *   <li>当目标 {@code obsBackendUrl} 指向本机实例（默认）时，直接调用 Spring 注入的 Java Service/Controller，零网络开销。</li>
 *   <li>当用户在设置中指定了远程 {@code obsBackendUrl}（如局域网另一台直播机）时，自动通过 {@link RestClient} 调用远程 REST API。</li>
 * </ul>
 */
@Service
public class ObsControlGateway {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "cookie", "rawcookie", "sessdata", "bili_jct", "buvid3",
            "dedeuserid", "apikey", "api_key", "authorization"
    );

    private final OverlayController overlayController;
    private final TimerService timerService;
    private final PkEngineService pkEngineService;
    private final PkAssetScannerService pkAssetScannerService;
    private final DanmakuFetcherService danmakuFetcherService;
    private final NeteaseMusicService neteaseMusicService;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private final int primaryPort;
    private final int standalonePort;

    @Autowired
    public ObsControlGateway(OverlayController overlayController,
                             TimerService timerService,
                             PkEngineService pkEngineService,
                             PkAssetScannerService pkAssetScannerService,
                             DanmakuFetcherService danmakuFetcherService,
                             NeteaseMusicService neteaseMusicService,
                             ObjectMapper objectMapper,
                             AiProperties aiProperties,
                             @Value("${server.port:8080}") int primaryPort) {
        this(
                overlayController, timerService, pkEngineService, pkAssetScannerService,
                danmakuFetcherService, neteaseMusicService, objectMapper,
                RestClient.builder().build(), primaryPort,
                aiProperties == null ? 3001 : aiProperties.getStandalonePort()
        );
    }

    public ObsControlGateway(OverlayController overlayController,
                             TimerService timerService,
                             PkEngineService pkEngineService,
                             PkAssetScannerService pkAssetScannerService,
                             DanmakuFetcherService danmakuFetcherService,
                             NeteaseMusicService neteaseMusicService,
                             ObjectMapper objectMapper,
                             RestClient restClient,
                             int primaryPort,
                             int standalonePort) {
        this.overlayController = overlayController;
        this.timerService = timerService;
        this.pkEngineService = pkEngineService;
        this.pkAssetScannerService = pkAssetScannerService;
        this.danmakuFetcherService = danmakuFetcherService;
        this.neteaseMusicService = neteaseMusicService;
        this.objectMapper = objectMapper;
        this.restClient = restClient;
        this.primaryPort = primaryPort;
        this.standalonePort = standalonePort;
    }

    public boolean isLocalTarget(String obsBackendUrl) {
        if (obsBackendUrl == null || obsBackendUrl.isBlank()) {
            return true;
        }
        try {
            URI uri = URI.create(obsBackendUrl.trim());
            String host = uri.getHost();
            if (host == null) {
                return true;
            }
            boolean loopback = "localhost".equalsIgnoreCase(host)
                    || "127.0.0.1".equals(host)
                    || "::1".equals(host)
                    || "[::1]".equals(host);
            if (!loopback) {
                return false;
            }
            int port = uri.getPort();
            if (port == -1) {
                return false;
            }
            return port == primaryPort || (standalonePort > 0 && port == standalonePort) || port == 8080;
        } catch (Exception ex) {
            return true;
        }
    }

    // ==================== Overlay ====================

    public Map<String, Object> getOverlayStatus(String obsUrl) {
        if (isLocalTarget(obsUrl)) {
            return overlayController.status();
        }
        return remoteGet(obsUrl, "/api/overlay/status");
    }

    public Map<String, Object> scanPkAssets(String obsUrl) {
        if (isLocalTarget(obsUrl)) {
            return pkAssetScannerService.scan();
        }
        return remoteGet(obsUrl, "/api/overlay/pk-assets");
    }

    public Map<String, Object> updateOverlayConfig(String obsUrl, Map<String, Object> body) {
        if (isLocalTarget(obsUrl)) {
            return overlayController.updateVisualConfig(body);
        }
        return remotePost(obsUrl, "/api/overlay/config", body);
    }

    // ==================== Timer ====================

    public Map<String, Object> getTimerStatus(String obsUrl) {
        if (isLocalTarget(obsUrl)) {
            return timerService.status();
        }
        return remoteGet(obsUrl, "/api/timer/status");
    }

    public Map<String, Object> startTimer(String obsUrl) {
        if (isLocalTarget(obsUrl)) {
            timerService.start();
            return timerService.status();
        }
        return remotePost(obsUrl, "/api/timer/start", Map.of());
    }

    public Map<String, Object> pauseTimer(String obsUrl) {
        if (isLocalTarget(obsUrl)) {
            timerService.pause();
            return timerService.status();
        }
        return remotePost(obsUrl, "/api/timer/pause", Map.of());
    }

    public Map<String, Object> resetTimer(String obsUrl) {
        if (isLocalTarget(obsUrl)) {
            timerService.reset();
            return timerService.status();
        }
        return remotePost(obsUrl, "/api/timer/reset", Map.of());
    }

    public Map<String, Object> setTimerTime(String obsUrl, long seconds) {
        if (isLocalTarget(obsUrl)) {
            timerService.setTargetSeconds(seconds);
            return timerService.status();
        }
        return remotePost(obsUrl, "/api/timer/time", Map.of("seconds", seconds));
    }

    public Map<String, Object> adjustTimer(String obsUrl, long delta) {
        if (isLocalTarget(obsUrl)) {
            timerService.adjustSeconds(delta);
            return timerService.status();
        }
        return remotePost(obsUrl, "/api/timer/adjust", Map.of("delta", delta));
    }

    public Map<String, Object> setTimerMode(String obsUrl, String mode) {
        if (isLocalTarget(obsUrl)) {
            timerService.setMode(TimerMode.from(mode));
            return timerService.status();
        }
        return remotePost(obsUrl, "/api/timer/mode", Map.of("mode", mode));
    }

    public Map<String, Object> configureClock(String obsUrl, String timeZone, String format) {
        if (isLocalTarget(obsUrl)) {
            timerService.configureClock(timeZone, format);
            return timerService.status();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (timeZone != null && !timeZone.isBlank()) {
            body.put("timeZone", timeZone);
        }
        if (format != null && !format.isBlank()) {
            body.put("format", format);
        }
        return remotePost(obsUrl, "/api/timer/clock", body);
    }

    // ==================== PK ====================

    public Map<String, Object> getPkStatus(String obsUrl) {
        if (isLocalTarget(obsUrl)) {
            return buildLocalPkStatus();
        }
        return remoteGet(obsUrl, "/api/pk/status");
    }

    public Map<String, Object> configurePk(String obsUrl,
                                           String keywordA,
                                           String keywordB,
                                           Long windowSeconds,
                                           Integer thresholdHigh,
                                           Integer thresholdLow,
                                           String mode) {
        if (isLocalTarget(obsUrl)) {
            String kA = keywordA != null ? keywordA : pkEngineService.getKeywordA();
            String kB = keywordB != null ? keywordB : pkEngineService.getKeywordB();
            long win = windowSeconds != null ? windowSeconds : pkEngineService.getWindowSeconds();
            int high = thresholdHigh != null ? thresholdHigh : pkEngineService.getThresholdHigh();
            int low = thresholdLow != null ? thresholdLow : pkEngineService.getThresholdLow();
            CountingMode resolvedMode = mode != null
                    ? CountingMode.from(mode)
                    : pkEngineService.getCountingMode();
            pkEngineService.configure(kA, kB, win, high, low, resolvedMode);
            return buildLocalPkStatus();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (keywordA != null) body.put("keywordA", keywordA);
        if (keywordB != null) body.put("keywordB", keywordB);
        if (windowSeconds != null) body.put("windowSeconds", windowSeconds);
        if (thresholdHigh != null) body.put("thresholdHigh", thresholdHigh);
        if (thresholdLow != null) body.put("thresholdLow", thresholdLow);
        if (mode != null) body.put("mode", mode);
        return remotePost(obsUrl, "/api/pk/configure", body);
    }

    public Map<String, Object> simulatePkState(String obsUrl, int state) {
        if (isLocalTarget(obsUrl)) {
            pkEngineService.simulateState(state);
            return buildLocalPkStatus();
        }
        return remotePost(obsUrl, "/api/pk/simulate", Map.of("state", state));
    }

    public Map<String, Object> injectPkDanmaku(String obsUrl,
                                               String text,
                                               String username,
                                               String userId,
                                               String badgeName,
                                               int badgeLevel) {
        if (isLocalTarget(obsUrl)) {
            pkEngineService.onDanmaku(text, username, userId, badgeName, badgeLevel);
            return buildLocalPkStatus();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("text", text);
        body.put("username", username);
        body.put("userId", userId);
        body.put("badgeName", badgeName);
        body.put("badgeLevel", badgeLevel);
        return remotePost(obsUrl, "/api/pk/danmaku", body);
    }

    public Map<String, Object> resetPk(String obsUrl) {
        if (isLocalTarget(obsUrl)) {
            pkEngineService.resetAndBroadcast();
            return buildLocalPkStatus();
        }
        return remotePost(obsUrl, "/api/pk/reset", Map.of());
    }

    public Map<String, Object> stopPk(String obsUrl) {
        if (isLocalTarget(obsUrl)) {
            pkEngineService.stop();
            pkEngineService.resetAndBroadcast();
            return buildLocalPkStatus();
        }
        return remotePost(obsUrl, "/api/pk/stop", Map.of());
    }

    // ==================== Danmaku ====================

    public Map<String, Object> getDanmakuStatus(String obsUrl) {
        if (isLocalTarget(obsUrl)) {
            return danmakuFetcherService.status();
        }
        return remoteGet(obsUrl, "/api/danmaku/status");
    }

    public Map<String, Object> addBlockedWord(String obsUrl, String word) {
        if (isLocalTarget(obsUrl)) {
            danmakuFetcherService.addBlockedWord(word);
            return danmakuFetcherService.status();
        }
        return remotePost(obsUrl, "/api/danmaku/blocked-words", Map.of("word", word));
    }

    public Map<String, Object> removeBlockedWord(String obsUrl, String word) {
        if (isLocalTarget(obsUrl)) {
            danmakuFetcherService.removeBlockedWord(word);
            return danmakuFetcherService.status();
        }
        return remotePost(obsUrl, "/api/danmaku/blocked-words/remove", Map.of("word", word));
    }

    public Map<String, Object> updateDanmakuFilters(String obsUrl,
                                                    Collection<String> blockedWords,
                                                    Boolean filterSpam,
                                                    Long spamWindowMillis,
                                                    Integer spamMaxMessages,
                                                    Boolean minimumBadgeEnabled,
                                                    Integer minimumBadgeLevel) {
        if (isLocalTarget(obsUrl)) {
            danmakuFetcherService.configureFilters(
                    blockedWords, filterSpam, spamWindowMillis, spamMaxMessages,
                    minimumBadgeEnabled, minimumBadgeLevel
            );
            return danmakuFetcherService.status();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (blockedWords != null) body.put("blockedWords", new ArrayList<>(blockedWords));
        if (filterSpam != null) body.put("filterSpam", filterSpam);
        if (spamWindowMillis != null) body.put("spamWindowMillis", spamWindowMillis);
        if (spamMaxMessages != null) body.put("spamMaxMessages", spamMaxMessages);
        if (minimumBadgeEnabled != null) body.put("minimumBadgeEnabled", minimumBadgeEnabled);
        if (minimumBadgeLevel != null) body.put("minimumBadgeLevel", minimumBadgeLevel);
        return remotePost(obsUrl, "/api/danmaku/filters", body);
    }

    public Map<String, Object> updateDanmakuLinkage(String obsUrl,
                                                    Boolean pkForwardingEnabled,
                                                    Boolean timerLinkageEnabled,
                                                    Integer giftTimerDeltaSeconds,
                                                    Map<String, Integer> keywordTimerRules) {
        if (isLocalTarget(obsUrl)) {
            danmakuFetcherService.configureLinkage(
                    pkForwardingEnabled, timerLinkageEnabled, giftTimerDeltaSeconds, keywordTimerRules
            );
            return danmakuFetcherService.status();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (pkForwardingEnabled != null) body.put("pkForwardingEnabled", pkForwardingEnabled);
        if (timerLinkageEnabled != null) body.put("timerLinkageEnabled", timerLinkageEnabled);
        if (giftTimerDeltaSeconds != null) body.put("giftTimerDeltaSeconds", giftTimerDeltaSeconds);
        if (keywordTimerRules != null) body.put("keywordTimerRules", keywordTimerRules);
        return remotePost(obsUrl, "/api/danmaku/linkage", body);
    }

    public Map<String, Object> connectDanmaku(String obsUrl, String platform, String roomId, String cookie) {
        if (isLocalTarget(obsUrl)) {
            String targetPlatform = (platform != null && !platform.isBlank())
                    ? platform
                    : danmakuFetcherService.getPlatform();
            String targetRoom = (roomId != null && !roomId.isBlank())
                    ? roomId
                    : danmakuFetcherService.getRoomId();
            if (cookie != null && !cookie.isBlank()) {
                danmakuFetcherService.setCookie(cookie);
            }
            danmakuFetcherService.connect(targetPlatform, targetRoom);
            return danmakuFetcherService.status();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (platform != null && !platform.isBlank()) body.put("platform", platform);
        if (roomId != null && !roomId.isBlank()) body.put("roomId", roomId);
        if (cookie != null && !cookie.isBlank()) body.put("cookie", cookie);
        return remotePost(obsUrl, "/api/danmaku/connect", body);
    }

    public Map<String, Object> disconnectDanmaku(String obsUrl) {
        if (isLocalTarget(obsUrl)) {
            danmakuFetcherService.disconnect();
            return danmakuFetcherService.status();
        }
        return remotePost(obsUrl, "/api/danmaku/disconnect", Map.of());
    }

    public Map<String, Object> sendMockDanmaku(String obsUrl, Map<String, Object> params) {
        if (isLocalTarget(obsUrl)) {
            boolean random = Boolean.TRUE.equals(params.get("random"))
                    || (params.get("content") == null && params.get("username") == null);
            DanmakuMessage sent;
            boolean delivered;
            if (random) {
                sent = danmakuFetcherService.createRandomMockDanmaku();
                delivered = danmakuFetcherService.sendMockDanmaku(sent);
            } else {
                boolean isGift = Boolean.TRUE.equals(params.get("isGift"));
                int badgeLevel = params.get("badgeLevel") instanceof Number n
                        ? n.intValue()
                        : (isGift ? 20 : 10);
                sent = danmakuFetcherService.createMockDanmaku(
                        strOrEmpty(params.get("userId")),
                        strOrEmpty(params.get("username")),
                        strOrEmpty(params.get("userAvatar")),
                        strOrEmpty(params.get("content")),
                        strOrEmpty(params.get("badgeName")),
                        badgeLevel,
                        isGift
                );
                delivered = danmakuFetcherService.sendMockDanmaku(sent);
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("delivered", delivered);
            response.put("message", sent.toEventData());
            response.put("status", danmakuFetcherService.status());
            return response;
        }
        return remotePost(obsUrl, "/api/danmaku/mock", params);
    }

    public Map<String, Object> toggleMockStream(String obsUrl, boolean enabled, Long intervalMillis) {
        if (isLocalTarget(obsUrl)) {
            if (enabled) {
                danmakuFetcherService.startMockStream(
                        intervalMillis != null ? intervalMillis : DanmakuFetcherService.DEFAULT_MOCK_STREAM_INTERVAL_MILLIS
                );
            } else {
                danmakuFetcherService.stopMockStream();
            }
            return danmakuFetcherService.status();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", enabled);
        if (intervalMillis != null) body.put("intervalMillis", intervalMillis);
        return remotePost(obsUrl, "/api/danmaku/mock/stream", body);
    }

    // ==================== Music ====================

    public Map<String, Object> getMusicStatus(String obsUrl) {
        if (isLocalTarget(obsUrl)) {
            return neteaseMusicService.status();
        }
        return remoteGet(obsUrl, "/api/music/status");
    }

    public Map<String, Object> configureMusic(String obsUrl,
                                              String listenerMode,
                                              String localApiUrl,
                                              Boolean lyricsEnabled,
                                              Long pollIntervalMillis) {
        if (isLocalTarget(obsUrl)) {
            if (listenerMode != null && !listenerMode.isBlank()) {
                neteaseMusicService.setListenerMode(ListenerMode.from(listenerMode));
            }
            if (localApiUrl != null && !localApiUrl.isBlank()) {
                neteaseMusicService.setLocalApiUrl(localApiUrl);
            }
            if (lyricsEnabled != null) {
                neteaseMusicService.setLyricsEnabled(lyricsEnabled);
            }
            if (pollIntervalMillis != null) {
                neteaseMusicService.setPollIntervalMillis(pollIntervalMillis);
            }
            return neteaseMusicService.status();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (listenerMode != null) body.put("listenerMode", listenerMode);
        if (localApiUrl != null) body.put("localApiUrl", localApiUrl);
        if (lyricsEnabled != null) body.put("lyricsEnabled", lyricsEnabled);
        if (pollIntervalMillis != null) body.put("pollIntervalMillis", pollIntervalMillis);
        return remotePost(obsUrl, "/api/music/config", body);
    }

    public Map<String, Object> clearMusicCache(String obsUrl) {
        if (isLocalTarget(obsUrl)) {
            neteaseMusicService.clearCache();
            return neteaseMusicService.status();
        }
        return remotePost(obsUrl, "/api/music/cache/clear", Map.of());
    }

    public Map<String, Object> pollMusicNow(String obsUrl) {
        if (isLocalTarget(obsUrl)) {
            neteaseMusicService.pollOnce();
            return neteaseMusicService.status();
        }
        return remotePost(obsUrl, "/api/music/poll", Map.of());
    }

    public Map<String, Object> pushTestTrack(String obsUrl, Map<String, Object> track) {
        if (isLocalTarget(obsUrl)) {
            neteaseMusicService.pushTestTrack(
                    strOrNull(track.get("songName")),
                    strOrNull(track.get("artist")),
                    strOrNull(track.get("album")),
                    strOrNull(track.get("coverUrl")),
                    intOrNull(track.get("duration")),
                    intOrNull(track.get("progress")),
                    boolOrNull(track.get("isPlaying")),
                    strOrNull(track.get("lyric"))
            );
            return neteaseMusicService.status();
        }
        return remotePost(obsUrl, "/api/music/test", track);
    }

    // ==================== Aggregated Status & Snapshots ====================

    public Map<String, Object> getAllStatus(String obsUrl) {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("overlay", getOverlayStatus(obsUrl));
        all.put("timer", getTimerStatus(obsUrl));
        all.put("pk", getPkStatus(obsUrl));
        all.put("danmaku", getDanmakuStatus(obsUrl));
        all.put("music", getMusicStatus(obsUrl));
        return all;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> captureSanitizedSnapshot(String obsUrl) {
        Map<String, Object> all = getAllStatus(obsUrl);
        Map<String, Object> overlay = asMap(all.get("overlay"));
        Map<String, Object> timer = asMap(all.get("timer"));
        Map<String, Object> pk = asMap(all.get("pk"));
        Map<String, Object> danmaku = asMap(all.get("danmaku"));
        Map<String, Object> music = asMap(all.get("music"));

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("capturedAt", Instant.now().toString());
        snapshot.put("overlay", overlay.get("visualConfig") instanceof Map<?, ?> vc ? vc : overlay);

        Map<String, Object> timerSnap = new LinkedHashMap<>();
        timerSnap.put("timerMode", timer.get("timerMode"));
        timerSnap.put("targetSeconds", timer.get("targetSeconds"));
        timerSnap.put("timeZone", timer.get("timeZone"));
        timerSnap.put("clockFormat", timer.get("clockFormat"));
        snapshot.put("timer", timerSnap);

        Map<String, Object> pkSnap = new LinkedHashMap<>();
        pkSnap.put("keywordA", pk.get("keywordA"));
        pkSnap.put("keywordB", pk.get("keywordB"));
        pkSnap.put("mode", pk.get("mode"));
        pkSnap.put("windowSeconds", pk.get("windowSeconds"));
        pkSnap.put("thresholdHigh", pk.get("thresholdHigh"));
        pkSnap.put("thresholdLow", pk.get("thresholdLow"));
        snapshot.put("pk", pkSnap);

        Map<String, Object> dmSnap = new LinkedHashMap<>();
        dmSnap.put("platform", danmaku.get("platform"));
        dmSnap.put("roomId", danmaku.get("roomId"));
        dmSnap.put("blockedWords", danmaku.get("blockedWords"));
        dmSnap.put("filterSpam", danmaku.get("filterSpam"));
        dmSnap.put("spamWindowMillis", danmaku.get("spamWindowMillis"));
        dmSnap.put("spamMaxMessages", danmaku.get("spamMaxMessages"));
        dmSnap.put("minimumBadgeEnabled", danmaku.get("minimumBadgeEnabled"));
        dmSnap.put("minimumBadgeLevel", danmaku.get("minimumBadgeLevel"));
        dmSnap.put("pkForwardingEnabled", danmaku.get("pkForwardingEnabled"));
        dmSnap.put("timerLinkageEnabled", danmaku.get("timerLinkageEnabled"));
        dmSnap.put("giftTimerDeltaSeconds", danmaku.get("giftTimerDeltaSeconds"));
        dmSnap.put("keywordTimerRules", danmaku.get("keywordTimerRules"));
        snapshot.put("danmaku", dmSnap);

        Map<String, Object> musicSnap = new LinkedHashMap<>();
        musicSnap.put("listenerMode", music.get("listenerMode"));
        musicSnap.put("localApiUrl", music.get("localApiUrl"));
        musicSnap.put("lyricsEnabled", music.get("lyricsEnabled"));
        musicSnap.put("pollIntervalMillis", music.get("pollIntervalMillis"));
        snapshot.put("music", musicSnap);

        return (Map<String, Object>) sanitizeSensitiveData(snapshot);
    }

    public Map<String, Object> applySnapshot(String obsUrl, Map<String, Object> snapshot) {
        List<String> appliedSections = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (snapshot == null) {
            return Map.of("appliedSections", appliedSections, "warnings", warnings);
        }

        Map<String, Object> overlaySnap = asMap(snapshot.get("overlay"));
        if (!overlaySnap.isEmpty()) {
            try {
                updateOverlayConfig(obsUrl, overlaySnap);
                appliedSections.add("overlay");
            } catch (Exception ex) {
                warnings.add("overlay: " + ex.getMessage());
            }
        }

        Map<String, Object> timerSnap = asMap(snapshot.get("timer"));
        if (!timerSnap.isEmpty()) {
            try {
                String mode = strOrNull(timerSnap.get("timerMode"));
                if ("COUNTDOWN".equalsIgnoreCase(mode) || "COUNTUP".equalsIgnoreCase(mode)) {
                    setTimerMode(obsUrl, mode.toUpperCase(Locale.ROOT));
                }
                Long target = longOrNull(timerSnap.get("targetSeconds"));
                if (target != null && target >= 0) {
                    setTimerTime(obsUrl, target);
                }
                configureClock(obsUrl, strOrNull(timerSnap.get("timeZone")), strOrNull(timerSnap.get("clockFormat")));
                appliedSections.add("timer");
            } catch (Exception ex) {
                warnings.add("timer: " + ex.getMessage());
            }
        }

        Map<String, Object> pkSnap = asMap(snapshot.get("pk"));
        if (!pkSnap.isEmpty()) {
            try {
                configurePk(
                        obsUrl,
                        strOrNull(pkSnap.get("keywordA")),
                        strOrNull(pkSnap.get("keywordB")),
                        longOrNull(pkSnap.get("windowSeconds")),
                        intOrNull(pkSnap.get("thresholdHigh")),
                        intOrNull(pkSnap.get("thresholdLow")),
                        strOrNull(pkSnap.get("mode"))
                );
                appliedSections.add("pk");
            } catch (Exception ex) {
                warnings.add("pk: " + ex.getMessage());
            }
        }

        Map<String, Object> dmSnap = asMap(snapshot.get("danmaku"));
        if (!dmSnap.isEmpty()) {
            try {
                List<String> blocked = toStringList(dmSnap.get("blockedWords"));
                updateDanmakuFilters(
                        obsUrl,
                        blocked,
                        boolOrNull(dmSnap.get("filterSpam")),
                        longOrNull(dmSnap.get("spamWindowMillis")),
                        intOrNull(dmSnap.get("spamMaxMessages")),
                        boolOrNull(dmSnap.get("minimumBadgeEnabled")),
                        intOrNull(dmSnap.get("minimumBadgeLevel"))
                );
                updateDanmakuLinkage(
                        obsUrl,
                        boolOrNull(dmSnap.get("pkForwardingEnabled")),
                        boolOrNull(dmSnap.get("timerLinkageEnabled")),
                        intOrNull(dmSnap.get("giftTimerDeltaSeconds")),
                        toIntegerMap(dmSnap.get("keywordTimerRules"))
                );
                appliedSections.add("danmaku");
            } catch (Exception ex) {
                warnings.add("danmaku: " + ex.getMessage());
            }
        }

        Map<String, Object> musicSnap = asMap(snapshot.get("music"));
        if (!musicSnap.isEmpty()) {
            try {
                configureMusic(
                        obsUrl,
                        strOrNull(musicSnap.get("listenerMode")),
                        strOrNull(musicSnap.get("localApiUrl")),
                        boolOrNull(musicSnap.get("lyricsEnabled")),
                        longOrNull(musicSnap.get("pollIntervalMillis"))
                );
                appliedSections.add("music");
            } catch (Exception ex) {
                warnings.add("music: " + ex.getMessage());
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("appliedSections", appliedSections);
        out.put("warnings", warnings);
        return out;
    }

    /**
     * 递归剔除快照/审计参数中的敏感字段（cookie、sessdata、bili_jct、apikey 等）。
     */
    public static Object sanitizeSensitiveData(Object value) {
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(sanitizeSensitiveData(item));
            }
            return out;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() == null) {
                    continue;
                }
                String key = entry.getKey().toString();
                if (SENSITIVE_KEYS.contains(key.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                out.put(key, sanitizeSensitiveData(entry.getValue()));
            }
            return out;
        }
        return value;
    }

    // ==================== Private Helpers ====================

    private Map<String, Object> buildLocalPkStatus() {
        int[] counts = pkEngineService.currentCounts();
        int countA = counts[0];
        int countB = counts[1];
        int total = countA + countB;
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("running", pkEngineService.isRunning());
        map.put("keywordA", pkEngineService.getKeywordA());
        map.put("keywordB", pkEngineService.getKeywordB());
        map.put("mode", pkEngineService.getCountingMode().name());
        map.put("windowSeconds", pkEngineService.getWindowSeconds());
        map.put("thresholdHigh", pkEngineService.getThresholdHigh());
        map.put("thresholdLow", pkEngineService.getThresholdLow());
        map.put("countA", countA);
        map.put("countB", countB);
        map.put("ratioA", total == 0 ? 0.5 : Math.round(countA * 1000.0 / total) / 1000.0);
        map.put("ratioB", total == 0 ? 0.5 : Math.round(countB * 1000.0 / total) / 1000.0);
        map.put("currentState", pkEngineService.getCurrentState());
        return map;
    }

    private Map<String, Object> remoteGet(String baseUrl, String path) {
        String url = baseUrl.replaceAll("/+$", "") + path;
        String raw = restClient.get()
                .uri(url)
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(String.class);
        return parseJsonMap(raw);
    }

    private Map<String, Object> remotePost(String baseUrl, String path, Map<String, Object> body) {
        String url = baseUrl.replaceAll("/+$", "") + path;
        String raw = restClient.post()
                .uri(url)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(body == null ? Map.of() : body)
                .retrieve()
                .body(String.class);
        return parseJsonMap(raw);
    }

    private Map<String, Object> parseJsonMap(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(raw, MAP_TYPE);
        } catch (Exception ex) {
            return Map.of("raw", raw);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        if (obj instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (e.getKey() != null) {
                    copy.put(e.getKey().toString(), e.getValue());
                }
            }
            return copy;
        }
        return Map.of();
    }

    private static String strOrEmpty(Object v) {
        return v == null ? "" : v.toString();
    }

    private static String strOrNull(Object v) {
        if (v == null) return null;
        String s = v.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static Integer intOrNull(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(v.toString().trim());
        } catch (Exception ex) {
            return null;
        }
    }

    private static Long longOrNull(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(v.toString().trim());
        } catch (Exception ex) {
            return null;
        }
    }

    private static Boolean boolOrNull(Object v) {
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        String s = v.toString().trim();
        if ("true".equalsIgnoreCase(s)) return true;
        if ("false".equalsIgnoreCase(s)) return false;
        return null;
    }

    private static List<String> toStringList(Object v) {
        if (!(v instanceof Collection<?> col)) return null;
        List<String> out = new ArrayList<>();
        for (Object item : col) {
            if (item != null) out.add(item.toString());
        }
        return out;
    }

    private static Map<String, Integer> toIntegerMap(Object v) {
        if (!(v instanceof Map<?, ?> raw)) return null;
        Map<String, Integer> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            if (e.getKey() == null) continue;
            Integer val = intOrNull(e.getValue());
            if (val != null) {
                out.put(e.getKey().toString(), val);
            }
        }
        return out;
    }
}
