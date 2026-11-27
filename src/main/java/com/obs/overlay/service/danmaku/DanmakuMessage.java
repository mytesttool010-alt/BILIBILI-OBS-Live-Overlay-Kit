package com.obs.overlay.service.danmaku;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一的直播弹幕/礼物事件模型，字段严格对应 PRD §3.2 {@code DANMAKU_MESSAGE} 协议规范。
 */
public record DanmakuMessage(
        String userId,
        String username,
        String userAvatar,
        String content,
        String badgeName,
        int badgeLevel,
        boolean isGift
) {
    public DanmakuMessage {
        userId = userId == null ? "" : userId.trim();
        username = username == null ? "" : username.trim();
        userAvatar = userAvatar == null ? "" : userAvatar.trim();
        content = content == null ? "" : content;
        badgeName = badgeName == null ? "" : badgeName.trim();
        badgeLevel = Math.max(0, badgeLevel);
    }

    /**
     * 转换为严格符合 PRD §3.2 的 {@code DANMAKU_MESSAGE} data 负载。
     */
    public Map<String, Object> toEventData() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("userId", userId);
        data.put("username", username);
        data.put("userAvatar", userAvatar);
        data.put("content", content);
        data.put("badgeName", badgeName);
        data.put("badgeLevel", badgeLevel);
        data.put("isGift", isGift);
        return data;
    }
}
