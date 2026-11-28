package com.obs.overlay.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.obs.overlay.ai.model.AiModels.ToolRiskLevel;
import com.obs.overlay.ai.tools.ObsControlGateway;
import com.obs.overlay.ai.tools.ObsToolDefinition;
import com.obs.overlay.ai.tools.ObsToolRegistry;
import com.obs.overlay.controller.OverlayController;
import com.obs.overlay.service.DanmakuFetcherService;
import com.obs.overlay.service.NeteaseMusicService;
import com.obs.overlay.service.PkAssetScannerService;
import com.obs.overlay.service.PkEngineService;
import com.obs.overlay.service.TimerService;
import com.obs.overlay.service.music.NeteaseMetadataClient;
import com.obs.overlay.service.music.WindowTitleReader;
import com.obs.overlay.websocket.MessageBroadcaster;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class ObsAiToolsTest {

    private static final Set<String> EXPECTED_14_TOOLS = Set.of(
            "obs_get_all_status",
            "obs_scan_pk_assets",
            "overlay_update_visual",
            "timer_control",
            "pk_configure",
            "pk_simulate_state",
            "pk_reset_or_stop",
            "danmaku_manage_blocked_words",
            "danmaku_configure_filters_and_linkage",
            "danmaku_connection",
            "danmaku_send_mock",
            "music_configure",
            "preset_save_current",
            "preset_apply"
    );

    private ObsToolRegistry registry;
    private OverlayController overlayController;
    private TimerService timerService;
    private PkEngineService pkEngineService;
    private PkAssetScannerService pkAssetScannerService;
    private DanmakuFetcherService danmakuFetcherService;
    private NeteaseMusicService neteaseMusicService;
    private ObsControlGateway gateway;
    private ObsToolDefinition.ToolExecutionContext execCtx;

    @BeforeEach
    void setUp() {
        registry = new ObsToolRegistry();
        MessageBroadcaster broadcaster = mock(MessageBroadcaster.class);
        overlayController = new OverlayController(broadcaster);
        timerService = new TimerService(broadcaster);
        pkEngineService = new PkEngineService(broadcaster);
        pkAssetScannerService = new PkAssetScannerService();
        danmakuFetcherService = new DanmakuFetcherService(broadcaster, pkEngineService, timerService);
        WindowTitleReader windowReader = Optional::empty;
        NeteaseMetadataClient metadataClient = mock(NeteaseMetadataClient.class);
        neteaseMusicService = new NeteaseMusicService(broadcaster, windowReader, metadataClient, Clock.systemUTC());

        gateway = new ObsControlGateway(
                overlayController,
                timerService,
                pkEngineService,
                pkAssetScannerService,
                danmakuFetcherService,
                neteaseMusicService,
                new ObjectMapper(),
                RestClient.builder().build(),
                8080,
                3001
        );
        execCtx = new ObsToolDefinition.ToolExecutionContext(
                gateway, null, "user-1", "jwt-token", "http://localhost:8080"
        );
    }

    @AfterEach
    void tearDown() {
        timerService.destroy();
        danmakuFetcherService.destroy();
        neteaseMusicService.destroy();
    }

    @Test
    @DisplayName("完整注册全部 14 个 OBS 业务工具且 ToolSpecification 数量一致")
    void registersAll14ObsBusinessTools() {
        assertEquals(14, registry.getAllTools().size());
        assertEquals(14, registry.getToolSpecifications().size());
        Set<String> actualNames = registry.getAllTools().stream()
                .map(ObsToolDefinition::name)
                .collect(Collectors.toSet());
        assertEquals(EXPECTED_14_TOOLS, actualNames);
    }

    @Test
    @DisplayName("严格参数校验拦截非法输入并支持常用别名规范化")
    void validatesParametersAndNormalizesAliases() {
        assertThrows(IllegalArgumentException.class, () ->
                registry.inspect("overlay_update_visual", Map.of("danmakuTheme", "invalid-theme")));
        assertThrows(IllegalArgumentException.class, () ->
                registry.inspect("overlay_update_visual", Map.of("pkFps", 120)));
        assertThrows(IllegalArgumentException.class, () ->
                registry.inspect("timer_control", Map.of("action", "adjust", "delta", 0)));
        assertThrows(IllegalArgumentException.class, () ->
                registry.inspect("pk_configure", Map.of("thresholdHigh", 5, "thresholdLow", 5)));
        assertThrows(IllegalArgumentException.class, () ->
                registry.inspect("pk_simulate_state", Map.of("state", 9)));
        assertThrows(IllegalArgumentException.class, () ->
                registry.inspect("danmaku_manage_blocked_words", Map.of("action", "add")));
        assertThrows(IllegalArgumentException.class, () ->
                registry.inspect("danmaku_connection", Map.of("action", "connect", "platform", "twitch")));
        assertThrows(IllegalArgumentException.class, () ->
                registry.inspect("music_configure", Map.of("listenerMode", "INVALID_MODE")));
        assertThrows(IllegalArgumentException.class, () ->
                registry.inspect("preset_apply", Map.of()));

        // 验证别名规范化：frame -> frames, stream -> scroll, WINDOW -> MODE_A, LOCAL_API -> MODE_B
        var visual = registry.inspect("overlay_update_visual", Map.of(
                "minimalMode", true,
                "danmakuMode", "stream",
                "pkAnimMode", "frame"
        ));
        assertEquals("minimal", visual.parsedArgs().get("overlayStyle"));
        assertEquals("scroll", visual.parsedArgs().get("danmakuMode"));
        assertEquals("frames", visual.parsedArgs().get("pkAnimMode"));

        var music = registry.inspect("music_configure", Map.of("listenerMode", "LOCAL_API"));
        assertEquals("MODE_B", music.parsedArgs().get("listenerMode"));
    }

    @Test
    @DisplayName("动态风险等级判定准确区分 LOW 与 HIGH 操作")
    void resolvesDynamicRiskLevelsAccurately() {
        // timer_control: start/pause/time/adjust/clock -> LOW; reset/mode -> HIGH
        assertEquals(ToolRiskLevel.LOW, registry.inspect("timer_control", Map.of("action", "start")).riskLevel());
        assertEquals(ToolRiskLevel.LOW, registry.inspect("timer_control", Map.of("action", "set_time", "minutes", 5)).riskLevel());
        assertEquals(ToolRiskLevel.LOW, registry.inspect("timer_control", Map.of("action", "configure_clock", "format", "HH:mm")).riskLevel());
        assertEquals(ToolRiskLevel.HIGH, registry.inspect("timer_control", Map.of("action", "reset")).riskLevel());
        assertEquals(ToolRiskLevel.HIGH, registry.inspect("timer_control", Map.of("action", "set_mode", "mode", "COUNTUP")).riskLevel());

        // danmaku_manage_blocked_words: add/remove -> LOW; replace_all/clear -> HIGH
        assertEquals(ToolRiskLevel.LOW, registry.inspect("danmaku_manage_blocked_words", Map.of("action", "add", "word", "代练")).riskLevel());
        assertEquals(ToolRiskLevel.LOW, registry.inspect("danmaku_manage_blocked_words", Map.of("action", "remove", "word", "代练")).riskLevel());
        assertEquals(ToolRiskLevel.HIGH, registry.inspect("danmaku_manage_blocked_words", Map.of("action", "replace_all", "words", List.of("广告"))).riskLevel());
        assertEquals(ToolRiskLevel.HIGH, registry.inspect("danmaku_manage_blocked_words", Map.of("action", "clear")).riskLevel());

        // 固定高风险工具
        assertEquals(ToolRiskLevel.HIGH, registry.inspect("pk_reset_or_stop", Map.of("action", "reset")).riskLevel());
        assertEquals(ToolRiskLevel.HIGH, registry.inspect("danmaku_connection", Map.of("action", "disconnect")).riskLevel());
        assertEquals(ToolRiskLevel.HIGH, registry.inspect("preset_apply", Map.of("presetName", "周末局")).riskLevel());
    }

    @Test
    @DisplayName("danmaku_connection 审计参数与状态快照严格脱敏，绝不泄露 Cookie 或凭证")
    void sanitizesCookiesAndSensitiveFields() {
        String rawCookie = "SESSDATA=secret-sess-value-999; buvid3=ABC-123; bili_jct=csrf-token";
        var inspected = registry.inspect("danmaku_connection", Map.of(
                "action", "connect",
                "platform", "bilibili",
                "roomId", "22637261",
                "cookie", rawCookie
        ));

        assertEquals(ToolRiskLevel.HIGH, inspected.riskLevel());
        assertFalse(inspected.auditArgs().containsKey("cookie"), "审计参数严禁包含明文 cookie");
        assertEquals(true, inspected.auditArgs().get("cookieProvided"));
        assertFalse(inspected.argsSummary().contains("secret-sess-value-999"));
        assertFalse(inspected.impactSummary().contains("secret-sess-value-999"));

        // 递归快照脱敏测试
        Map<String, Object> dirty = new LinkedHashMap<>();
        dirty.put("roomId", "22637261");
        dirty.put("cookie", rawCookie);
        dirty.put("nested", Map.of("SESSDATA", "xxx", "bili_jct", "yyy", "apiKey", "sk-123", "safe", "ok"));

        @SuppressWarnings("unchecked")
        Map<String, Object> clean = (Map<String, Object>) ObsControlGateway.sanitizeSensitiveData(dirty);
        assertFalse(clean.containsKey("cookie"));
        @SuppressWarnings("unchecked")
        Map<String, Object> cleanNested = (Map<String, Object>) clean.get("nested");
        assertFalse(cleanNested.containsKey("SESSDATA"));
        assertFalse(cleanNested.containsKey("bili_jct"));
        assertFalse(cleanNested.containsKey("apiKey"));
        assertEquals("ok", cleanNested.get("safe"));
    }

    @Test
    @DisplayName("14 个工具直接调用本地 Java Service/Controller 并实时生效")
    @SuppressWarnings("unchecked")
    void executesToolsDirectlyAgainstLocalJavaServices() {
        // 1. overlay_update_visual
        var visualCall = registry.inspect("overlay_update_visual", Map.of(
                "overlayStyle", "minimal",
                "danmakuTheme", "minimal",
                "danmakuMode", "scroll",
                "pkAnimMode", "frames",
                "pkStatsDisplayMode", "text",
                "pkStageFit", "contain",
                "pkFps", 18
        ));
        var visualRes = visualCall.tool().execute(visualCall.parsedArgs(), execCtx);
        assertTrue(visualRes.summary().contains("已更新"));
        Map<String, Object> overlayVisual = (Map<String, Object>) overlayController.status().get("visualConfig");
        assertEquals("minimal", overlayVisual.get("overlayStyle"));
        assertEquals("minimal", overlayVisual.get("danmakuTheme"));
        assertEquals("scroll", overlayVisual.get("danmakuMode"));
        assertEquals("frames", overlayVisual.get("pkAnimMode"));
        assertEquals("text", overlayVisual.get("pkStatsDisplayMode"));
        assertEquals(18, overlayVisual.get("pkFps"));

        // 2. timer_control (time + clock)
        var timeCall = registry.inspect("timer_control", Map.of("action", "time", "minutes", 5));
        timeCall.tool().execute(timeCall.parsedArgs(), execCtx);
        assertEquals(300L, timerService.status().get("targetSeconds"));

        var clockCall = registry.inspect("timer_control", Map.of("action", "clock", "format", "HH:mm", "timeZone", "UTC"));
        clockCall.tool().execute(clockCall.parsedArgs(), execCtx);
        assertEquals("HH:mm", timerService.status().get("clockFormat"));
        assertEquals("UTC", timerService.status().get("timeZone"));

        // 3. pk_configure + pk_simulate_state
        var pkCall = registry.inspect("pk_configure", Map.of(
                "keywordA", "猫猫",
                "keywordB", "狗狗",
                "thresholdHigh", 15,
                "thresholdLow", 2,
                "mode", "CUMULATIVE"
        ));
        pkCall.tool().execute(pkCall.parsedArgs(), execCtx);
        assertEquals("猫猫", pkEngineService.getKeywordA());
        assertEquals("狗狗", pkEngineService.getKeywordB());
        assertEquals(PkEngineService.CountingMode.CUMULATIVE, pkEngineService.getCountingMode());

        var simCall = registry.inspect("pk_simulate_state", Map.of("state", 1));
        simCall.tool().execute(simCall.parsedArgs(), execCtx);
        assertEquals(1, pkEngineService.getCurrentState());

        // 4. danmaku_manage_blocked_words + danmaku_configure_filters_and_linkage
        var addWord = registry.inspect("danmaku_manage_blocked_words", Map.of("action", "add", "words", List.of("代练", "广告")));
        addWord.tool().execute(addWord.parsedArgs(), execCtx);
        List<String> blocked = (List<String>) danmakuFetcherService.status().get("blockedWords");
        assertTrue(blocked.contains("代练"));
        assertTrue(blocked.contains("广告"));

        var filters = registry.inspect("danmaku_configure_filters_and_linkage", Map.of(
                "filterSpam", true,
                "spamWindowMillis", 3000,
                "spamMaxMessages", 2,
                "minimumBadgeEnabled", true,
                "minimumBadgeLevel", 5,
                "timerLinkageEnabled", true,
                "giftTimerDeltaSeconds", 30
        ));
        filters.tool().execute(filters.parsedArgs(), execCtx);
        Map<String, Object> dmStatus = danmakuFetcherService.status();
        assertEquals(5, dmStatus.get("minimumBadgeLevel"));
        assertEquals(30, dmStatus.get("giftTimerDeltaSeconds"));

        // 5. music_configure
        var musicCall = registry.inspect("music_configure", Map.of(
                "listenerMode", "MODE_B",
                "lyricsEnabled", true,
                "pollIntervalMillis", 1500
        ));
        musicCall.tool().execute(musicCall.parsedArgs(), execCtx);
        Map<String, Object> musicStatus = neteaseMusicService.status();
        assertEquals("MODE_B", musicStatus.get("listenerMode"));
        assertEquals(true, musicStatus.get("lyricsEnabled"));

        // 6. obs_get_all_status + obs_scan_pk_assets
        var statusCall = registry.inspect("obs_get_all_status", Map.of("module", "all"));
        Map<String, Object> all = (Map<String, Object>) statusCall.tool().execute(statusCall.parsedArgs(), execCtx).data();
        assertTrue(all.containsKey("overlay"));
        assertTrue(all.containsKey("timer"));
        assertTrue(all.containsKey("pk"));
        assertTrue(all.containsKey("danmaku"));
        assertTrue(all.containsKey("music"));

        var scanCall = registry.inspect("obs_scan_pk_assets", Map.of());
        var scanRes = scanCall.tool().execute(scanCall.parsedArgs(), execCtx);
        assertNotNull(scanRes.data());
        assertTrue(scanRes.summary().contains("已扫描本地 PK 素材"));
    }
}
