package com.obs.overlay.service.music;

import java.util.Optional;

/**
 * 本地网易云音乐窗口标题读取器抽象（便于在单元测试或非 Windows 环境下替换实现）。
 */
@FunctionalInterface
public interface WindowTitleReader {

    /**
     * 读取当前本地网易云音乐主窗口标题（格式通常为 {@code 歌名 - 歌手}）。
     * 未找到窗口、处于未播放状态或非 Windows 环境时返回 {@link Optional#empty()}。
     */
    Optional<String> readNeteaseWindowTitle();//可选类型
}
