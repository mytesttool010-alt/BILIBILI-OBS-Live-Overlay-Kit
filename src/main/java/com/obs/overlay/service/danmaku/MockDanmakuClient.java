package com.obs.overlay.service.danmaku;

import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 本地模拟（Mock）弹幕客户端适配器，便于未开播或在离线环境下联调过滤、渲染与模块联动。
 */
@Component
public class MockDanmakuClient implements DanmakuClient {

    private volatile boolean connected;
    private volatile String roomId = "";
    private volatile DanmakuListener listener;

    @Override
    public String platform() {
        return "mock";
    }

    @Override
    public Set<String> aliases() {
        return Set.of("local", "test");
    }

    @Override
    public synchronized void connect(String roomId, DanmakuListener listener) {
        String normalizedRoomId = (roomId == null || roomId.isBlank()) ? "mock-room" : roomId.trim();
        this.roomId = normalizedRoomId;
        this.listener = listener;
        this.connected = true;
        if (listener != null) {
            listener.onConnected(platform(), normalizedRoomId);
        }
    }

    @Override
    public synchronized void disconnect() {
        boolean wasConnected = this.connected;
        String previousRoomId = this.roomId;
        DanmakuListener previousListener = this.listener;
        this.connected = false;
        this.listener = null;
        if (wasConnected && previousListener != null) {
            previousListener.onDisconnected(platform(), previousRoomId, "Manual disconnect", false);
        }
    }

    @Override
    public boolean isConnected() {
        return connected;
    }

    @Override
    public String currentRoomId() {
        return roomId;
    }

    /** 向当前已连接的监听器注入一条模拟弹幕。 */
    public boolean emit(DanmakuMessage message) {
        DanmakuListener currentListener = this.listener;
        if (!connected || currentListener == null || message == null) {
            return false;
        }
        currentListener.onMessage(message);
        return true;
    }
}
