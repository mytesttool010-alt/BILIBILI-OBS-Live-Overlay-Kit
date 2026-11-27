package com.obs.overlay.service.danmaku;

import java.util.Set;

/**
 * 直播平台弹幕客户端统一抽象接口（可扩展适配器模式）。
 *
 * <p>新增平台（如虎牙、抖音、Twitch 等）只需实现该接口并注册为 Spring Bean，
 * 或调用 {@code DanmakuFetcherService.registerClient(...)} 即可接入。
 */
public interface DanmakuClient {

    /** 平台唯一标准标识（小写，如 {@code bilibili}、{@code douyu}、{@code mock}）。 */
    String platform();

    /** 平台可选别名（如 {@code bili}、{@code b站}），用于兼容不同配置写法。 */
    default Set<String> aliases() {
        return Set.of();
    }

    /**
     * 连接到指定直播间。
     *
     * @param roomId   直播间房间号
     * @param listener 弹幕与连接状态回调监听器
     */
    void connect(String roomId, DanmakuListener listener);

    /** 主动断开当前连接并释放网络资源与心跳任务。 */
    void disconnect();

    /** 当前是否处于已连接状态。 */
    boolean isConnected();

    /** 返回当前连接（或最近连接）的房间号，未连接时返回空字符串。 */
    String currentRoomId();

    /** 返回短号解析后的真实房间号；无需解析的平台默认返回 {@link #currentRoomId()}。 */
    default String resolvedRoomId() {
        return currentRoomId();
    }

    /**
     * 可选：设置平台认证凭证（例如 B 站浏览器 Cookie，含 {@code buvid3} / {@code SESSDATA}，非推流密钥）。
     * 实现类不得在日志中打印明文凭证。
     */
    default void setCookie(String cookie) {
    }

    /** 当前适配器是否已配置认证凭证。 */
    default boolean hasCookie() {
        return false;
    }
}
