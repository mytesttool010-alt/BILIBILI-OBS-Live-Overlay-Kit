package com.obs.overlay.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PkAssetScannerServiceTest {

    @Test
    @DisplayName("自动发现 Lottie JSON 与分状态子目录 PNG 序列帧，并按数字自然排序")
    void scansLottieJsonAndStateSubdirectoriesInNaturalOrder(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("state-1.json"), "{\"v\":\"5.12.2\",\"layers\":[]}");
        Files.writeString(tempDir.resolve("custom_anim.json"), "{\"v\":\"5.12.2\",\"layers\":[]}");

        Path state1Dir = Files.createDirectory(tempDir.resolve("state-1"));
        Files.write(state1Dir.resolve("frame_10.png"), new byte[]{1});
        Files.write(state1Dir.resolve("frame_2.png"), new byte[]{2});
        Files.write(state1Dir.resolve("frame_1.png"), new byte[]{3});

        PkAssetScannerService scanner = new PkAssetScannerService(List.of(tempDir));
        Map<String, Object> result = scanner.scan();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> lottieFiles = (List<Map<String, Object>>) result.get("lottieFiles");
        assertEquals(2, lottieFiles.size());

        @SuppressWarnings("unchecked")
        Map<String, String> suggestedLottie = (Map<String, String>) result.get("suggestedLottieUrls");
        assertEquals("/assets/pk/state-1.json", suggestedLottie.get("1"));

        @SuppressWarnings("unchecked")
        Map<String, Object> suggestedFrames = (Map<String, Object>) result.get("suggestedFrameSources");
        @SuppressWarnings("unchecked")
        List<String> state1Frames = (List<String>) suggestedFrames.get("1");
        assertEquals(List.of(
                "/assets/pk/state-1/frame_1.png",
                "/assets/pk/state-1/frame_2.png",
                "/assets/pk/state-1/frame_10.png"
        ), state1Frames);
    }

    @Test
    @DisplayName("自动分组根目录散落 PNG 序列帧（含中文与空格文件名 URL 编码 + 自然排序）")
    void groupsRootChineseAndSpacedPngSequencesWithUrlEncoding(@TempDir Path tempDir) throws IOException {
        Files.write(tempDir.resolve("合成 1_00010.png"), new byte[]{1});
        Files.write(tempDir.resolve("合成 1_00000.png"), new byte[]{2});
        Files.write(tempDir.resolve("合成 1_00002.png"), new byte[]{3});

        PkAssetScannerService scanner = new PkAssetScannerService(List.of(tempDir));
        Map<String, Object> result = scanner.scan();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> groups = (List<Map<String, Object>>) result.get("frameGroups");
        assertEquals(1, groups.size());
        assertEquals(3, groups.get(0).get("count"));

        @SuppressWarnings("unchecked")
        List<String> frames = (List<String>) groups.get(0).get("frames");
        assertEquals(List.of(
                "/assets/pk/%E5%90%88%E6%88%90%201_00000.png",
                "/assets/pk/%E5%90%88%E6%88%90%201_00002.png",
                "/assets/pk/%E5%90%88%E6%88%90%201_00010.png"
        ), frames);

        // 单一未分状态序列应自动填充为 S1~S5 推荐，开箱即用
        @SuppressWarnings("unchecked")
        Map<String, Object> suggestedFrames = (Map<String, Object>) result.get("suggestedFrameSources");
        assertEquals(frames, suggestedFrames.get("1"));
        assertEquals(frames, suggestedFrames.get("5"));
    }

    @Test
    @DisplayName("按前缀识别根目录 state1_00000.png 序列帧，并对仅有 .js 文件给出明确告警")
    void groupsPrefixedStateSequencesAndWarnsAboutStrayJs(@TempDir Path tempDir) throws IOException {
        Files.write(tempDir.resolve("state2_00001.png"), new byte[]{1});
        Files.write(tempDir.resolve("state2_00000.png"), new byte[]{2});
        Files.writeString(tempDir.resolve("state-1.js"), "console.log('not lottie');");

        PkAssetScannerService scanner = new PkAssetScannerService(List.of(tempDir));
        Map<String, Object> result = scanner.scan();

        @SuppressWarnings("unchecked")
        Map<String, Object> suggestedFrames = (Map<String, Object>) result.get("suggestedFrameSources");
        assertEquals(List.of(
                "/assets/pk/state2_00000.png",
                "/assets/pk/state2_00001.png"
        ), suggestedFrames.get("2"));
        assertNull(suggestedFrames.get("1"));

        @SuppressWarnings("unchecked")
        List<String> warnings = (List<String>) result.get("warnings");
        assertTrue(warnings.stream().anyMatch(w -> w.contains(".js") && w.contains(".json")));
    }
}
