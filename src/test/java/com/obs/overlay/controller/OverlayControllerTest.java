package com.obs.overlay.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.obs.overlay.service.PkAssetScannerService;
import com.obs.overlay.websocket.MessageBroadcaster;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class OverlayControllerTest {

    @Test
    @DisplayName("状态接口返回当前 WebSocket 在线客户端数与视觉配置")
    void statusReportsConnectedClientsAndVisualConfig() {
        MessageBroadcaster broadcaster = mock(MessageBroadcaster.class);
        when(broadcaster.connectedClientCount()).thenReturn(3);
        OverlayController controller = new OverlayController(broadcaster);

        Map<String, Object> status = controller.status();
        assertEquals(3, status.get("connectedClients"));
        assertEquals("/ws/overlay", status.get("wsEndpoint"));

        @SuppressWarnings("unchecked")
        Map<String, Object> visual = (Map<String, Object>) status.get("visualConfig");
        assertEquals("default", visual.get("overlayStyle"));
        assertEquals("neon", visual.get("danmakuTheme"));
        assertEquals("wall", visual.get("danmakuMode"));
        assertEquals("css", visual.get("pkAnimMode"));
        assertTrue(visual.containsKey("pkLottieUrls"));
        assertTrue(visual.containsKey("pkFrameSources"));
    }

    @Test
    @DisplayName("更新前端主题、PK 动画模式、Lottie URL 与序列帧数组时广播并持久化")
    void updateVisualConfigBroadcastsAndPersistsPkAssets(@TempDir Path tempDir) {
        MessageBroadcaster broadcaster = mock(MessageBroadcaster.class);
        Path configFile = tempDir.resolve("overlay-config.json");
        OverlayController controller = new OverlayController(
                broadcaster, new PkAssetScannerService(List.of(tempDir)), new ObjectMapper(), configFile);

        Map<String, String> lottieUrls = Map.of("1", "/assets/pk/state-1.json", "3", "/assets/pk/state-3.json");
        Map<String, Object> frameSources = Map.of(
                "1", List.of("/assets/pk/state-1/frame_001.png", "/assets/pk/state-1/frame_002.png"),
                "2", "/assets/pk/state-2.gif"
        );

        Map<String, Object> voteConfig = Map.of(
                "enabled", true,
                "preset", "custom",
                "template", "{username} 支持 {keyword}！{sideText} {customText}",
                "customText", "感谢应援",
                "textA", "蓝方加速",
                "textB", "红方反击",
                "position", "bottom-left",
                "maxItems", 4,
                "durationMs", 5000
        );

        controller.updateVisualConfig(Map.ofEntries(
                Map.entry("overlayStyle", "minimal"),
                Map.entry("danmakuTheme", "pixel"),
                Map.entry("danmakuMode", "scroll"),
                Map.entry("pkAnimMode", "frames"),
                Map.entry("pkFps", 24),
                Map.entry("pkStatsDisplayMode", "text"),
                Map.entry("pkStageFit", "contain"),
                Map.entry("timerSound", false),
                Map.entry("pkLottieUrls", lottieUrls),
                Map.entry("pkFrameSources", frameSources),
                Map.entry("pkVoteConfig", voteConfig)
        ));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(broadcaster).broadcast(eq("OVERLAY_CONFIG"), captor.capture());

        Map<String, Object> payload = captor.getValue();
        assertEquals("minimal", payload.get("overlayStyle"));
        assertEquals("pixel", payload.get("danmakuTheme"));
        assertEquals("scroll", payload.get("danmakuMode"));
        assertEquals("frames", payload.get("pkAnimMode"));
        assertEquals(24, payload.get("pkFps"));
        assertEquals("text", payload.get("pkStatsDisplayMode"));
        assertEquals("contain", payload.get("pkStageFit"));
        assertEquals(false, payload.get("timerSound"));
        assertEquals(lottieUrls, payload.get("pkLottieUrls"));
        assertEquals(frameSources, payload.get("pkFrameSources"));
        assertEquals(voteConfig, payload.get("pkVoteConfig"));
        assertTrue(Files.isRegularFile(configFile));

        // 重新实例化控制器加载持久化文件，应完整恢复 overlayStyle、pkStatsDisplayMode、pkVoteConfig、pkLottieUrls 与 pkFrameSources
        OverlayController reloaded = new OverlayController(
                broadcaster, new PkAssetScannerService(List.of(tempDir)), new ObjectMapper(), configFile);
        reloaded.initPersistedConfig();
        @SuppressWarnings("unchecked")
        Map<String, Object> restoredVisual = (Map<String, Object>) reloaded.status().get("visualConfig");
        assertEquals("minimal", restoredVisual.get("overlayStyle"));
        assertEquals("frames", restoredVisual.get("pkAnimMode"));
        assertEquals(24, restoredVisual.get("pkFps"));
        assertEquals("text", restoredVisual.get("pkStatsDisplayMode"));
        assertEquals("contain", restoredVisual.get("pkStageFit"));
        assertEquals(lottieUrls, restoredVisual.get("pkLottieUrls"));
        assertEquals(frameSources, restoredVisual.get("pkFrameSources"));
        assertEquals(voteConfig, restoredVisual.get("pkVoteConfig"));

        assertThrows(IllegalArgumentException.class,
                () -> controller.updateVisualConfig(Map.of("overlayStyle", "fancy")));
        assertThrows(IllegalArgumentException.class,
                () -> controller.updateVisualConfig(Map.of("pkStatsDisplayMode", "chart")));

        assertThrows(IllegalArgumentException.class,
                () -> controller.updateVisualConfig(Map.of("danmakuTheme", "unknown")));
        assertThrows(IllegalArgumentException.class,
                () -> controller.updateVisualConfig(Map.of("pkAnimMode", "invalid")));
        assertThrows(IllegalArgumentException.class,
                () -> controller.updateVisualConfig(Map.of("pkLottieUrls", Map.of("9", "/assets/pk/x.json"))));
    }
}
