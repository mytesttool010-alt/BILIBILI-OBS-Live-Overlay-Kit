package com.obs.overlay.controller;

import com.obs.overlay.service.DanmakuFetcherService;
import com.obs.overlay.service.danmaku.DanmakuMessage;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 弹幕引擎配置、连接与本地模拟测试 REST 控制器。
 *
 * <p>基础路径：{@code /api/danmaku}，供 OBS Admin Dock（{@code admin.html}）调用。
 */
@RestController
@RequestMapping("/api/danmaku")
public class DanmakuController {

    private final DanmakuFetcherService danmakuService;

    public DanmakuController(DanmakuFetcherService danmakuService) {
        this.danmakuService = danmakuService;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return danmakuService.status();
    }

    /**
     * 连接或切换直播间。
     * Body: {@code {"platform":"bilibili","roomId":"22637261","cookie":"..."}}
     * （{@code platform} 与 {@code cookie} 均为可选；若传入非空 {@code cookie} 会先热更新凭证再连接，不落明文日志）。
     */
    //常见使用场景：一个接口既支持不带任何参数调用（执行默认逻辑），也支持在请求体中传入 JSON 参数进行条件过滤或自定义配置。
    @PostMapping("/connect")
    public Map<String, Object> connect(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> payload = body == null ? Map.of() : body;
        String platform = stringValue(payload.get("platform"), danmakuService.getPlatform());
        String roomId = stringValue(payload.get("roomId"), danmakuService.getRoomId());
        if (payload.containsKey("cookie")) {
            String rawCookie = stringValue(payload.get("cookie"), "");
            if (!rawCookie.isBlank()) {
                danmakuService.setCookie(rawCookie);
            }
        }
        danmakuService.connect(platform, roomId);
        return danmakuService.status();
    }

    /**
     * 热更新或清除认证凭证（可选：B 站浏览器 Cookie，含 {@code buvid3} / {@code SESSDATA}，非推流密钥）。
     * Body: {@code {"cookie":"SESSDATA=...; buvid3=...", "reconnect": false}} 或 {@code {"clear": true}}。
     * 返回状态仅包含脱敏提示（{@code hasCookie}/{@code cookieHint}），绝不回显明文 Cookie。
     */
    @PostMapping({"/credentials", "/cookie"})
    public Map<String, Object> updateCredentials(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> payload = body == null ? Map.of() : body;
        boolean clear = Boolean.TRUE.equals(toBoolean(payload.get("clear")));
        if (clear) {
            danmakuService.clearCookie();
        } else {
            danmakuService.setCookie(stringValue(payload.get("cookie"), ""));
        }
        boolean reconnect = Boolean.TRUE.equals(toBoolean(payload.get("reconnect")));
        if (reconnect && !danmakuService.getRoomId().isBlank()) {
            danmakuService.connect(danmakuService.getPlatform(), danmakuService.getRoomId());
        }
        return danmakuService.status();
    }

    /** 断开直播间弹幕长连接并停止自动重连。 */
    @PostMapping("/disconnect")
    public Map<String, Object> disconnect() {
        danmakuService.disconnect();
        return danmakuService.status();
    }

    /**
     * 批量更新过滤配置（屏蔽词、防刷屏与勋章等级筛选，全部字段均为可选）。
     */
    @PostMapping("/filters")
    public Map<String, Object> updateFilters(@RequestBody Map<String, Object> body) {
        List<String> blockedWords = toStringList(body.get("blockedWords"));
        Boolean filterSpam = toBoolean(body.get("filterSpam"));
        Long spamWindowMillis = toLong(body.get("spamWindowMillis"), "spamWindowMillis");
        Integer spamMaxMessages = toInt(body.get("spamMaxMessages"), "spamMaxMessages");//检测时间内最多发多少信息
        Boolean minimumBadgeEnabled = toBoolean(body.get("minimumBadgeEnabled"));
        Integer minimumBadgeLevel = toInt(body.get("minimumBadgeLevel"), "minimumBadgeLevel");

        danmakuService.configureFilters(
                blockedWords, filterSpam, spamWindowMillis, spamMaxMessages,
                minimumBadgeEnabled, minimumBadgeLevel
        );
        return danmakuService.status();
    }

    /** 动态添加一个屏蔽词。Body: {@code {"word":"广告"}}。 */
    @PostMapping("/blocked-words")
    public Map<String, Object> addBlockedWord(@RequestBody Map<String, Object> body) {
        danmakuService.addBlockedWord(stringValue(body.get("word"), null));
        return danmakuService.status();
    }

    /** 动态删除一个屏蔽词（Query 参数形式：{@code DELETE /api/danmaku/blocked-words?word=广告}）。 */
    @DeleteMapping("/blocked-words")
    public Map<String, Object> deleteBlockedWord(@RequestParam("word") String word) {
        danmakuService.removeBlockedWord(word);
        return danmakuService.status();
    }

    /** 动态删除一个屏蔽词（JSON Body 形式，便于前端统一 POST 调用）。 */
    @PostMapping("/blocked-words/remove")
    public Map<String, Object> removeBlockedWord(@RequestBody Map<String, Object> body) {
        danmakuService.removeBlockedWord(stringValue(body.get("word"), null));
        return danmakuService.status();
    }

    /**
     * 配置跨模块联动规则（PK 转发、礼物加减时、关键词加减时映射）。
     */
    @PostMapping("/linkage")
    public Map<String, Object> updateLinkage(@RequestBody Map<String, Object> body) {
        Boolean pkForwardingEnabled = toBoolean(body.get("pkForwardingEnabled"));
        Boolean timerLinkageEnabled = toBoolean(body.get("timerLinkageEnabled"));
        Integer giftTimerDeltaSeconds = toInt(body.get("giftTimerDeltaSeconds"), "giftTimerDeltaSeconds");
        Map<String, Integer> keywordTimerRules = toIntegerMap(body.get("keywordTimerRules"));

        danmakuService.configureLinkage(
                pkForwardingEnabled, timerLinkageEnabled, giftTimerDeltaSeconds, keywordTimerRules
        );
        return danmakuService.status();
    }

    /**
     * 发送一条本地模拟弹幕或礼物事件（供未开播时预览和测试过滤/联动逻辑）。
     */
    @PostMapping("/mock")
    public Map<String, Object> sendMock(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> payload = body == null ? Map.of() : body;
        boolean delivered;
        DanmakuMessage sent;

        if (payload.isEmpty() || Boolean.TRUE.equals(toBoolean(payload.get("random")))) {
            sent = danmakuService.createRandomMockDanmaku();
            delivered = danmakuService.sendMockDanmaku(sent);
        } else {
            String userId = stringValue(payload.get("userId"), "");
            String username = stringValue(payload.get("username"), "");
            String userAvatar = stringValue(payload.get("userAvatar"), "");
            String content = stringValue(payload.get("content"), "");
            String badgeName = stringValue(payload.get("badgeName"), "");
            Integer badgeLevel = toInt(payload.get("badgeLevel"), "badgeLevel");
            Boolean isGift = toBoolean(payload.get("isGift"));
            boolean giftFlag = Boolean.TRUE.equals(isGift);
            int level = badgeLevel != null ? badgeLevel : (giftFlag ? 20 : 10);

            sent = danmakuService.createMockDanmaku(
                    userId, username, userAvatar, content, badgeName, level, giftFlag
            );
            delivered = danmakuService.sendMockDanmaku(sent);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("delivered", delivered);
        response.put("message", sent.toEventData());
        response.put("status", danmakuService.status());
        return response;
    }

    /**
     * 开启或停止本地模拟弹幕定时流。Body: {@code {"enabled": true, "intervalMillis": 2000}}。
     */
    @PostMapping("/mock/stream")
    public Map<String, Object> toggleMockStream(@RequestBody Map<String, Object> body) {
        Boolean enabled = toBoolean(body.get("enabled"));
        if (enabled == null) {
            throw new IllegalArgumentException("enabled must be true or false");
        }
        if (enabled) {
            Long interval = toLong(body.get("intervalMillis"), "intervalMillis");
            danmakuService.startMockStream(
                    interval != null ? interval : DanmakuFetcherService.DEFAULT_MOCK_STREAM_INTERVAL_MILLIS
            );
        } else {
            danmakuService.stopMockStream();
        }
        return danmakuService.status();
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

    private static List<String> toStringList(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof List<?> rawList) {
            List<String> result = new ArrayList<>();
            for (Object item : rawList) {
                if (item != null) {
                    result.add(item.toString());
                }
            }
            return result;
        }
        throw new IllegalArgumentException("blockedWords must be an array of strings");
    }

    private static Map<String, Integer> toIntegerMap(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?> rawMap)) {
            throw new IllegalArgumentException("keywordTimerRules must be a key-value object");
        }
        Map<String, Integer> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            Integer delta = toInt(entry.getValue(), "keywordTimerRules." + entry.getKey());
            if (delta != null) {
                result.put(entry.getKey().toString(), delta);
            }
        }
        return result;
    }
}
