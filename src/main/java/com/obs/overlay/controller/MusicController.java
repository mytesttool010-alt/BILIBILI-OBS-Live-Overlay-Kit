package com.obs.overlay.controller;

import com.obs.overlay.service.NeteaseMusicService;
import com.obs.overlay.service.NeteaseMusicService.ListenerMode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 网易云音乐监听与展示控制 REST 控制器。
 *
 * <p>基础路径：{@code /api/music}，供 OBS Admin Dock（{@code admin.html}）调用。
 */
@RestController
@RequestMapping("/api/music")
public class MusicController {

    private final NeteaseMusicService musicService;

    public MusicController(NeteaseMusicService musicService) {
        this.musicService = musicService;
    }

    /** 查询当前播放歌曲信息与监听配置。 */
    @GetMapping({"/status", "/current"})
    public Map<String, Object> status() {
        return musicService.status();
    }

    /**
     * 切换监听模式（{@code MODE_A} / {@code MODE_B}）。
     * Body: {@code {"mode": "MODE_A"}} 或 {@code {"listenerMode": "MODE_B"}}。
     */
    @PostMapping("/mode")
    public Map<String, Object> switchMode(@RequestBody Map<String, Object> body) {
        Object raw = body.containsKey("mode") ? body.get("mode") : body.get("listenerMode");
        musicService.setListenerMode(ListenerMode.from(stringValue(raw, null)));
        return musicService.status();
    }

    /**
     * 配置本地网易云 HTTP API 地址（模式 B）。
     * Body: {@code {"localApiUrl": "http://localhost:3000"}}（同时兼容 {@code url} 字段）。
     */
    @PostMapping("/api-url")
    public Map<String, Object> configureApiUrl(@RequestBody Map<String, Object> body) {
        Object raw = body.containsKey("localApiUrl") ? body.get("localApiUrl") : body.get("url");
        musicService.setLocalApiUrl(stringValue(raw, null));
        return musicService.status();
    }

    /**
     * 开启或关闭歌词展示。
     * Body: {@code {"enabled": true}} 或 {@code {"lyricsEnabled": true}}。
     */
    @PostMapping("/lyrics")
    public Map<String, Object> toggleLyrics(@RequestBody Map<String, Object> body) {
        Object raw = body.containsKey("enabled") ? body.get("enabled") : body.get("lyricsEnabled");
        Boolean enabled = toBoolean(raw);
        if (enabled == null) {
            throw new IllegalArgumentException("enabled must be true or false");
        }
        musicService.setLyricsEnabled(enabled);
        return musicService.status();
    }

    /**
     * 批量更新监听配置（全部字段可选：{@code listenerMode}/{@code mode}、{@code localApiUrl}、{@code lyricsEnabled}、{@code pollIntervalMillis}）。
     */
    @PostMapping("/config")
    public Map<String, Object> configure(@RequestBody Map<String, Object> body) {
        Object rawMode = body.containsKey("listenerMode") ? body.get("listenerMode") : body.get("mode");
        if (rawMode != null) {
            musicService.setListenerMode(ListenerMode.from(stringValue(rawMode, null)));
        }
        Object rawUrl = body.containsKey("localApiUrl") ? body.get("localApiUrl") : body.get("url");
        if (rawUrl != null) {
            musicService.setLocalApiUrl(stringValue(rawUrl, null));
        }
        Object rawLyrics = body.containsKey("lyricsEnabled") ? body.get("lyricsEnabled") : body.get("enabled");
        if (rawLyrics != null) {
            musicService.setLyricsEnabled(toBoolean(rawLyrics));
        }
        if (body.get("pollIntervalMillis") != null) {
            musicService.setPollIntervalMillis(toLong(body.get("pollIntervalMillis"), "pollIntervalMillis"));
        }
        return musicService.status();
    }

    /**
     * 手动推送测试歌曲数据并广播 {@code MUSIC_UPDATE} 事件（所有字段均可选，缺省使用示例歌曲）。
     */
    @PostMapping({"/test", "/mock"})
    public Map<String, Object> pushTestTrack(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> payload = body == null ? Map.of() : body;
        musicService.pushTestTrack(
                stringValue(payload.get("songName"), null),
                stringValue(payload.get("artist"), null),
                stringValue(payload.get("album"), null),
                stringValue(payload.get("coverUrl"), null),
                toInt(payload.get("duration"), "duration"),
                toInt(payload.get("progress"), "progress"),
                toBoolean(payload.get("isPlaying")),
                stringValue(payload.get("lyric"), null)
        );
        return musicService.status();
    }

    /** 立即触发一次轮询刷新。 */
    @PostMapping("/poll")
    public Map<String, Object> pollNow() {
        musicService.pollOnce();
        return musicService.status();
    }

    /** 清空本地元数据与歌词缓存。 */
    @PostMapping("/cache/clear")
    public Map<String, Object> clearCache() {
        musicService.clearCache();
        return musicService.status();
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalidRequest(IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(Map.of("error", exception.getMessage()));
    }

    private static String stringValue(Object value, String fallback) {
        return value == null ? fallback : value.toString();
    }

    private static Boolean toBoolean(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        String text = value.toString().trim();
        if ("true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text)) {
            return Boolean.parseBoolean(text);
        }
        throw new IllegalArgumentException("boolean values must be true or false");
    }

    private static Integer toInt(Object value, String fieldName) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(value.toString().trim());
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException(fieldName + " must be an integer");
        }
    }

    private static Long toLong(Object value, String fieldName) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(value.toString().trim());
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException(fieldName + " must be an integer");
        }
    }
}
