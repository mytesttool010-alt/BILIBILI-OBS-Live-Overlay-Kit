package com.obs.overlay.config;

import com.obs.overlay.websocket.OverlayWebSocketHandler;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration //告诉 Spring，这个类里面包含系统配置信息，启动时会自动加载并执行里面的配置逻辑（替代了传统的 XML 配置文件）。
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {
    private final OverlayWebSocketHandler overlayWebSocketHandler;

    public WebSocketConfig(OverlayWebSocketHandler overlayWebSocketHandler) {
        this.overlayWebSocketHandler = overlayWebSocketHandler;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(overlayWebSocketHandler, "/ws/overlay")
                .setAllowedOriginPatterns("*");
    }
}
