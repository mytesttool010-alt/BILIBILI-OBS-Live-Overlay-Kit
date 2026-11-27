package com.obs.overlay.service.music;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class WindowsNeteaseWindowTitleReaderTest {

    @Test
    @DisplayName("非 Windows 环境下优雅降级返回空且不抛出异常")
    void degradesGracefullyOnNonWindowsOs() {
        WindowsNeteaseWindowTitleReader linuxReader = new WindowsNeteaseWindowTitleReader("Linux");
        assertFalse(linuxReader.isWindowsSupported());
        assertEquals(Optional.empty(), linuxReader.readNeteaseWindowTitle());
    }

    @Test
    @DisplayName("窗口标题过滤器忽略非播放态标题并识别歌曲标题")
    void filtersGenericAndTrackTitles() {
        assertFalse(WindowsNeteaseWindowTitleReader.isTrackTitle(""));
        assertFalse(WindowsNeteaseWindowTitleReader.isTrackTitle("网易云音乐"));
        assertFalse(WindowsNeteaseWindowTitleReader.isTrackTitle("桌面歌词"));
        assertTrue(WindowsNeteaseWindowTitleReader.isTrackTitle("海阔天空 - Beyond"));
    }
}
