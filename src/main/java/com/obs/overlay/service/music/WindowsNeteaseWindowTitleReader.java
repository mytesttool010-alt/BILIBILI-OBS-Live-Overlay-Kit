package com.obs.overlay.service.music;

import com.sun.jna.Native;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.ptr.IntByReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 基于 JNA 的 Windows 本地网易云音乐窗口标题监听器（模式 A 核心组件）。
 *
 * <p>在非 Windows 操作系统或 JNA 原生库不可用时自动优雅降级，不抛出异常。
 */
@Component
public class WindowsNeteaseWindowTitleReader implements WindowTitleReader {

    private static final Logger log = LoggerFactory.getLogger(WindowsNeteaseWindowTitleReader.class);

    private static final String NETEASE_WINDOW_CLASS = "OrpheusBrowserHost";
    private static final String NETEASE_PROCESS_NAME = "cloudmusic.exe";
    private static final Set<String> IGNORED_TITLES = Set.of(
            "网易云音乐",
            "netease cloud music",
            "桌面歌词",
            "迷你模式"
    );

    private final boolean windowsOs;
    private final AtomicBoolean degradedLogged = new AtomicBoolean(false);

    public WindowsNeteaseWindowTitleReader() {
        this(System.getProperty("os.name", ""));
    }

    WindowsNeteaseWindowTitleReader(String osName) {
        this.windowsOs = osName != null && osName.toLowerCase(Locale.ROOT).contains("win");
    }

    public boolean isWindowsSupported() {
        return windowsOs;
    }

    @Override
    public Optional<String> readNeteaseWindowTitle() {
        if (!windowsOs) {
            if (degradedLogged.compareAndSet(false, true)) {
                log.info("[NeteaseMusic] Non-Windows OS detected; Mode A window listener is gracefully degraded.");
            }
            return Optional.empty();
        }
        try {
            AtomicReference<String> matchedTitle = new AtomicReference<>();
            User32.INSTANCE.EnumWindows((hwnd, pointer) -> {
                if (matchedTitle.get() != null) {
                    return false;
                }
                if (isNeteaseCandidateWindow(hwnd)) {
                    String title = readWindowText(hwnd);
                    if (isTrackTitle(title)) {
                        matchedTitle.set(title);
                        return false;
                    }
                }
                return true;
            }, null);
            return Optional.ofNullable(matchedTitle.get());
        } catch (Throwable error) {
            if (degradedLogged.compareAndSet(false, true)) {
                log.warn("[NeteaseMusic] JNA window inspection unavailable, degrading Mode A gracefully: {}",
                        error.getMessage());
            } else {
                log.debug("[NeteaseMusic] JNA window inspection error: {}", error.getMessage());
            }
            return Optional.empty();
        }
    }

    private boolean isNeteaseCandidateWindow(WinDef.HWND hwnd) {
        String className = readWindowClass(hwnd);
        if (NETEASE_WINDOW_CLASS.equalsIgnoreCase(className)) {
            return true;
        }
        // 兼容新版网易云客户端窗口类变动，补充校验进程镜像名 cloudmusic.exe
        if (!User32.INSTANCE.IsWindowVisible(hwnd)) {
            return false;
        }
        String processPath = resolveProcessImagePath(hwnd);
        return processPath.toLowerCase(Locale.ROOT).endsWith(NETEASE_PROCESS_NAME);
    }

    private static String readWindowText(WinDef.HWND hwnd) {
        int length = User32.INSTANCE.GetWindowTextLength(hwnd);
        if (length <= 0) {
            return "";
        }
        char[] buffer = new char[Math.min(length + 1, 512)];
        int read = User32.INSTANCE.GetWindowText(hwnd, buffer, buffer.length);
        return read > 0 ? Native.toString(buffer).trim() : "";
    }

    private static String readWindowClass(WinDef.HWND hwnd) {
        char[] buffer = new char[256];
        int read = User32.INSTANCE.GetClassName(hwnd, buffer, buffer.length);
        return read > 0 ? Native.toString(buffer).trim() : "";
    }

    private static String resolveProcessImagePath(WinDef.HWND hwnd) {
        IntByReference pidRef = new IntByReference();
        User32.INSTANCE.GetWindowThreadProcessId(hwnd, pidRef);
        int pid = pidRef.getValue();
        if (pid <= 0) {
            return "";
        }
        WinNT.HANDLE process = Kernel32.INSTANCE.OpenProcess(
                WinNT.PROCESS_QUERY_LIMITED_INFORMATION, false, pid);
        if (process == null) {
            return "";
        }
        try {
            char[] buffer = new char[1024];
            IntByReference size = new IntByReference(buffer.length);
            boolean ok = Kernel32.INSTANCE.QueryFullProcessImageName(process, 0, buffer, size);
            return ok && size.getValue() > 0 ? new String(buffer, 0, size.getValue()) : "";
        } finally {
            Kernel32.INSTANCE.CloseHandle(process);
        }
    }

    static boolean isTrackTitle(String title) {
        if (title == null || title.isBlank()) {
            return false;
        }
        String normalized = title.trim().toLowerCase(Locale.ROOT);
        if (IGNORED_TITLES.contains(normalized)) {
            return false;
        }
        return title.contains(" - ");
    }
}
