package com.obs.overlay.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.obs.overlay.service.PkAssetScannerService;
import com.obs.overlay.websocket.MessageBroadcaster;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * OBS Overlay 系统状态、PK 素材自动扫描与前端外观配置持久化/广播接口。
 *
 * <p>供 {@code admin.html} 查询当前 WebSocket 在线客户端数、扫描 {@code assets/pk/} 素材目录，
 * 并持久化且实时向所有 OBS 浏览器源广播弹幕主题样式、PK 动画模式、{@code pkLottieUrls} 与 {@code pkFrameSources}。
 */
@RestController
@RequestMapping("/api/overlay")
public class OverlayController {

    private static final Logger log = LoggerFactory.getLogger(OverlayController.class);

    private static final Set<String> VALID_DANMAKU_THEMES = Set.of("neon", "transparent", "minimal", "pixel");
    private static final Set<String> VALID_DANMAKU_MODES = Set.of("wall", "scroll");
    private static final Set<String> VALID_PK_ANIM_MODES = Set.of("css", "lottie", "frames");
    private static final Set<String> VALID_OVERLAY_STYLES = Set.of("default", "minimal");
    private static final Set<String> VALID_PK_STATS_MODES = Set.of("bar", "text");
    private static final Set<String> VALID_PK_STAGE_FITS = Set.of("cover", "contain");
    private static final Set<String> VALID_VOTE_POSITIONS = Set.of("bottom-center", "bottom-left", "bottom-right", "top-center");
    private static final Set<String> VALID_STATE_KEYS = Set.of("1", "2", "3", "4", "5");
    private final MessageBroadcaster broadcaster;
    private final PkAssetScannerService pkAssetScanner;
    private final ObjectMapper objectMapper;
    private final Path persistencePath;
    private final Object configLock = new Object();

    private String overlayStyle = "default";
    private String danmakuTheme = "neon";
    private String danmakuMode = "wall";
    private String pkAnimMode = "css";
    private int pkFps = 12;
    private String pkStatsDisplayMode = "bar";
    private String pkStageFit = "cover";
    private boolean timerSound = true;
    private Map<String, String> pkLottieUrls = new LinkedHashMap<>();
    private Map<String, Object> pkFrameSources = new LinkedHashMap<>();
    private Map<String, Object> pkVoteConfig = defaultVoteConfig();

    public OverlayController(MessageBroadcaster broadcaster) {
        this(broadcaster, new PkAssetScannerService(), new ObjectMapper(), null);
    }

    @Autowired
    public OverlayController(MessageBroadcaster broadcaster,
                             PkAssetScannerService pkAssetScanner,
                             ObjectMapper objectMapper) {
        this(broadcaster, pkAssetScanner, objectMapper, Path.of("data", "overlay-config.json"));
    }

    OverlayController(MessageBroadcaster broadcaster,
                      PkAssetScannerService pkAssetScanner,
                      ObjectMapper objectMapper,
                      Path persistencePath) {
        this.broadcaster = broadcaster;
        this.pkAssetScanner = pkAssetScanner == null ? new PkAssetScannerService() : pkAssetScanner;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        this.persistencePath = persistencePath;
    }

    @PostConstruct
    void initPersistedConfig() {
        loadPersistedConfig();
    }

    /** 查询当前在线 OBS WebSocket 客户端数量及全局视觉配置快照（自动补齐已扫描的 PK 素材）。 */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("connectedClients", broadcaster.connectedClientCount());
        response.put("wsEndpoint", "/ws/overlay");
        response.put("visualConfig", snapshotVisualConfig());
        return response;
    }

    /** 实时扫描 {@code assets/pk/} 目录下的 Lottie JSON、GIF 与 PNG 序列帧素材。 */
    @GetMapping("/pk-assets")
    public Map<String, Object> scanPkAssets() {
        return pkAssetScanner.scan();
    }

    /**
     * 更新前端外观配置、持久化到本地文件并通过 WebSocket 广播 {@code OVERLAY_CONFIG} 事件。
     * 所有字段均可选：{@code danmakuTheme}、{@code danmakuMode}、{@code pkAnimMode}、{@code pkFps}、
     * {@code timerSound}、{@code pkLottieUrls}、{@code pkFrameSources}。
     */
    @PostMapping("/config")
    public Map<String, Object> updateVisualConfig(@RequestBody Map<String, Object> body) {
        Map<String, Object> payload = body == null ? Map.of() : body;
        Map<String, Object> snapshot;
        synchronized (configLock) {
            applyConfigMapLocked(payload);
            persistConfigLocked();
            snapshot = snapshotVisualConfigLocked();
        }

        broadcaster.broadcast("OVERLAY_CONFIG", snapshot);
        return status();
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalidRequest(IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(Map.of("error", exception.getMessage()));
    }

    private void applyConfigMapLocked(Map<String, Object> body) {
        if (body.get("overlayStyle") != null) {
            String style = body.get("overlayStyle").toString().trim().toLowerCase(Locale.ROOT);
            if (!VALID_OVERLAY_STYLES.contains(style)) {
                throw new IllegalArgumentException("overlayStyle must be one of " + VALID_OVERLAY_STYLES);
            }
            overlayStyle = style;
        }
        if (body.get("danmakuTheme") != null) {
            String theme = body.get("danmakuTheme").toString().trim().toLowerCase(Locale.ROOT);
            if (!VALID_DANMAKU_THEMES.contains(theme)) {
                throw new IllegalArgumentException("danmakuTheme must be one of " + VALID_DANMAKU_THEMES);
            }
            danmakuTheme = theme;
        }
        if (body.get("danmakuMode") != null) {
            String mode = body.get("danmakuMode").toString().trim().toLowerCase(Locale.ROOT);
            if (!VALID_DANMAKU_MODES.contains(mode)) {
                throw new IllegalArgumentException("danmakuMode must be one of " + VALID_DANMAKU_MODES);
            }
            danmakuMode = mode;
        }
        if (body.get("pkAnimMode") != null) {
            String mode = body.get("pkAnimMode").toString().trim().toLowerCase(Locale.ROOT);
            if (!VALID_PK_ANIM_MODES.contains(mode)) {
                throw new IllegalArgumentException("pkAnimMode must be one of " + VALID_PK_ANIM_MODES);
            }
            pkAnimMode = mode;
        }
        if (body.get("pkFps") != null) {
            int fps = parseInt(body.get("pkFps"), "pkFps");
            if (fps < 1 || fps > 60) {
                throw new IllegalArgumentException("pkFps must be between 1 and 60");
            }
            pkFps = fps;
        }
        if (body.get("pkStatsDisplayMode") != null) {
            String statsMode = body.get("pkStatsDisplayMode").toString().trim().toLowerCase(Locale.ROOT);
            if (!VALID_PK_STATS_MODES.contains(statsMode)) {
                throw new IllegalArgumentException("pkStatsDisplayMode must be one of " + VALID_PK_STATS_MODES);
            }
            pkStatsDisplayMode = statsMode;
        }
        if (body.get("pkStageFit") != null) {
            String fit = body.get("pkStageFit").toString().trim().toLowerCase(Locale.ROOT);
            if (!VALID_PK_STAGE_FITS.contains(fit)) {
                throw new IllegalArgumentException("pkStageFit must be one of " + VALID_PK_STAGE_FITS);
            }
            pkStageFit = fit;
        }
        if (body.get("timerSound") != null) {
            timerSound = parseBoolean(body.get("timerSound"));
        }
        if (body.containsKey("pkLottieUrls") && body.get("pkLottieUrls") != null) {
            pkLottieUrls = parseLottieUrls(body.get("pkLottieUrls"));
        }
        if (body.containsKey("pkFrameSources") && body.get("pkFrameSources") != null) {
            pkFrameSources = parseFrameSources(body.get("pkFrameSources"));
        }
        if (body.containsKey("pkVoteConfig") && body.get("pkVoteConfig") != null) {
            pkVoteConfig = mergeVoteConfig(pkVoteConfig, body.get("pkVoteConfig"));
        }
    }

    private Map<String, Object> snapshotVisualConfig() {
        synchronized (configLock) {
            return snapshotVisualConfigLocked();
        }
    }

    private Map<String, Object> snapshotVisualConfigLocked() {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("overlayStyle", overlayStyle);
        cfg.put("danmakuTheme", danmakuTheme);
        cfg.put("danmakuMode", danmakuMode);
        cfg.put("pkAnimMode", pkAnimMode);
        cfg.put("pkFps", pkFps);
        cfg.put("pkStatsDisplayMode", pkStatsDisplayMode);
        cfg.put("pkStageFit", pkStageFit);
        cfg.put("timerSound", timerSound);
        cfg.put("pkLottieUrls", new LinkedHashMap<>(pkLottieUrls));
        cfg.put("pkFrameSources", deepCopyFrameSources(pkFrameSources));
        cfg.put("pkVoteConfig", new LinkedHashMap<>(pkVoteConfig));
        return cfg;
    }

    private static Map<String, Object> defaultVoteConfig() {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("enabled", true);
        cfg.put("preset", "standard");
        cfg.put("template", "{username} 投给了 {keyword}！{sideText} {customText}");
        cfg.put("customText", "");
        cfg.put("textA", "");
        cfg.put("textB", "");
        cfg.put("position", "bottom-center");
        cfg.put("maxItems", 3);
        cfg.put("durationMs", 4500);
        return cfg;
    }

    private static Map<String, Object> mergeVoteConfig(Map<String, Object> current, Object rawInput) {
        if (!(rawInput instanceof Map<?, ?> input)) {
            throw new IllegalArgumentException("pkVoteConfig must be an object");
        }
        Map<String, Object> next = new LinkedHashMap<>(current == null ? defaultVoteConfig() : current);
        if (input.get("enabled") != null) {
            next.put("enabled", parseBoolean(input.get("enabled")));
        }
        if (input.get("preset") != null) {
            next.put("preset", input.get("preset").toString().trim());
        }
        if (input.get("template") != null) {
            next.put("template", input.get("template").toString());
        }
        if (input.get("customText") != null) {
            next.put("customText", input.get("customText").toString().trim());
        }
        if (input.get("textA") != null) {
            next.put("textA", input.get("textA").toString().trim());
        }
        if (input.get("textB") != null) {
            next.put("textB", input.get("textB").toString().trim());
        }
        if (input.get("position") != null) {
            String pos = input.get("position").toString().trim().toLowerCase(Locale.ROOT);
            if (!VALID_VOTE_POSITIONS.contains(pos)) {
                throw new IllegalArgumentException("pkVoteConfig.position must be one of " + VALID_VOTE_POSITIONS);
            }
            next.put("position", pos);
        }
        if (input.get("maxItems") != null) {
            int maxItems = parseInt(input.get("maxItems"), "pkVoteConfig.maxItems");
            if (maxItems < 1 || maxItems > 8) {
                throw new IllegalArgumentException("pkVoteConfig.maxItems must be between 1 and 8");
            }
            next.put("maxItems", maxItems);
        }
        if (input.get("durationMs") != null) {
            int durationMs = parseInt(input.get("durationMs"), "pkVoteConfig.durationMs");
            if (durationMs < 1000 || durationMs > 20000) {
                throw new IllegalArgumentException("pkVoteConfig.durationMs must be between 1000 and 20000");
            }
            next.put("durationMs", durationMs);
        }
        return next;
    }

    @SuppressWarnings("unchecked")
    private void loadPersistedConfig() {
        if (persistencePath == null || !Files.isRegularFile(persistencePath)) {
            return;
        }
        try {
            Map<String, Object> loaded = objectMapper.readValue(persistencePath.toFile(), Map.class);
            if (loaded != null) {
                synchronized (configLock) {
                    applyConfigMapLocked(loaded);
                }
                log.info("[OverlayController] Loaded persisted visual config from {}", persistencePath);
            }
        } catch (Exception exception) {
            log.warn("[OverlayController] Failed to load persisted visual config from {}: {}",
                    persistencePath, exception.getMessage());
        }
    }

    private void persistConfigLocked() {
        if (persistencePath == null) {
            return;
        }
        try {
            Path parent = persistencePath.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            objectMapper.writerWithDefaultPrettyPrinter()
                    .writeValue(persistencePath.toFile(), snapshotVisualConfigLocked());
        } catch (IOException exception) {
            log.warn("[OverlayController] Failed to persist visual config to {}: {}",
                    persistencePath, exception.getMessage());
        }
    }

    private static Map<String, String> parseLottieUrls(Object value) {
        if (!(value instanceof Map<?, ?> rawMap)) {
            throw new IllegalArgumentException("pkLottieUrls must be an object mapping state 1-5 to URL");
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            String key = entry.getKey().toString().trim();
            if (!VALID_STATE_KEYS.contains(key)) {
                throw new IllegalArgumentException("pkLottieUrls state key must be 1-5, got: " + key);
            }
            String url = entry.getValue() == null ? "" : entry.getValue().toString().trim();
            if (!url.isEmpty()) {
                result.put(key, url);
            }
        }
        return result;
    }

    private static Map<String, Object> parseFrameSources(Object value) {
        if (!(value instanceof Map<?, ?> rawMap)) {
            throw new IllegalArgumentException("pkFrameSources must be an object mapping state 1-5 to URL, frame array, or pattern config");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            String key = entry.getKey().toString().trim();
            if (!VALID_STATE_KEYS.contains(key)) {
                throw new IllegalArgumentException("pkFrameSources state key must be 1-5, got: " + key);
            }
            Object rawVal = entry.getValue();
            if (rawVal instanceof String str) {
                String trimmed = str.trim();
                if (!trimmed.isEmpty()) {
                    result.put(key, trimmed);
                }
            } else if (rawVal instanceof List<?> list) {
                List<String> frames = new ArrayList<>();
                for (Object item : list) {
                    if (item != null && !item.toString().trim().isEmpty()) {
                        frames.add(item.toString().trim());
                    }
                }
                if (!frames.isEmpty()) {
                    result.put(key, frames);
                }
            } else if (rawVal instanceof Map<?, ?> patternMap) {
                Map<String, Object> normalized = new LinkedHashMap<>();
                for (Map.Entry<?, ?> pe : patternMap.entrySet()) {
                    if (pe.getKey() != null && pe.getValue() != null) {
                        normalized.put(pe.getKey().toString(), pe.getValue());
                    }
                }
                if (!normalized.isEmpty()) {
                    result.put(key, normalized);
                }
            } else {
                throw new IllegalArgumentException("Unsupported pkFrameSources value for state " + key);
            }
        }
        return result;
    }

    private static Map<String, Object> deepCopyFrameSources(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            Object val = entry.getValue();
            if (val instanceof List<?> list) {
                copy.put(entry.getKey(), new ArrayList<>(list));
            } else if (val instanceof Map<?, ?> map) {
                copy.put(entry.getKey(), new LinkedHashMap<>(map));
            } else {
                copy.put(entry.getKey(), val);
            }
        }
        return copy;
    }

    private static int parseInt(Object value, String fieldName) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException(fieldName + " must be an integer");
        }
    }

    private static boolean parseBoolean(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        String text = String.valueOf(value).trim();
        if ("true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text)) {
            return Boolean.parseBoolean(text);
        }
        throw new IllegalArgumentException("timerSound must be true or false");
    }
}
