package com.obs.overlay.service.danmaku;

/**
 * 弹幕客户端回调监听器，用于将各平台解析出的事件与连接生命周期回传给 {@code DanmakuFetcherService}。
 */
public interface DanmakuListener {

    /** 收到一条解析后的弹幕、礼物或高能事件。 */
    void onMessage(DanmakuMessage message);

    /** 长连接建立成功。 */
    default void onConnected(String platform, String roomId) {}

    /** 短房间号解析出真实房间号时回调，便于控制台提前展示真实房间号。 */
    default void onRoomResolved(String platform, String inputRoomId, String realRoomId) {}

    /**
     * 长连接断开。
     *
     * @param shouldReconnect {@code true} 表示非主动断开，上层服务应按重连策略自动重连
     */
    default void onDisconnected(String platform, String roomId, String reason, boolean shouldReconnect) {}

    /** 连接或协议解析过程中出现异常。 */
    default void onError(String platform, String roomId, Throwable error) {}
}
