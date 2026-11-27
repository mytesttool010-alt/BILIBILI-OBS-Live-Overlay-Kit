package com.obs.overlay.websocket;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

@Component
public class OverlayWebSocketHandler extends TextWebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(OverlayWebSocketHandler.class);
    private final MessageBroadcaster messageBroadcaster;

    public OverlayWebSocketHandler(MessageBroadcaster messageBroadcaster) {
        this.messageBroadcaster = messageBroadcaster;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        messageBroadcaster.addSession(session);
        log.info("Overlay client connected: {}", session.getId());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        messageBroadcaster.removeSession(session);
        log.info("Overlay client disconnected: {} ({})", session.getId(), status);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        log.debug("Ignoring inbound overlay message from {}: {}", session.getId(), message.getPayload());
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.warn("Overlay connection error for {}", session.getId(), exception);
        messageBroadcaster.removeSession(session);
    }
}
