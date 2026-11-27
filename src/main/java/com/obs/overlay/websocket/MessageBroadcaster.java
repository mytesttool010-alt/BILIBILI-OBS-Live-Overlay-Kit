package com.obs.overlay.websocket;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class MessageBroadcaster {
    private static final Logger log = LoggerFactory.getLogger(MessageBroadcaster.class);
    private final ObjectMapper objectMapper;
    private final Set<WebSocketSession> sessions = ConcurrentHashMap.newKeySet();

    public MessageBroadcaster(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public void addSession(WebSocketSession session) { sessions.add(session); }
    public void removeSession(WebSocketSession session) { sessions.remove(session); }
    public int connectedClientCount() { return sessions.size(); }

    /** Broadcasts an event using the common envelope defined in the PRD. */
    public void broadcast(String event, Object data) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("event", event);
        envelope.put("timestamp", Instant.now().toEpochMilli());
        envelope.put("data", data == null ? Map.of() : data);
        broadcastEnvelope(envelope);
    }

    /**
     * 序列化一个内部的、已经封装的事件。这是有意不公开的，
     * 这样调用者就无法发送违反 PRD 定义的 WebSocket 协议的负载。
     */
    private void broadcastEnvelope(Map<String, Object> payload) {
        try {
            sendJson(objectMapper.writeValueAsString(payload));
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("Unable to serialize WebSocket message", exception);
        }
    }

    private void sendJson(String json) {
        TextMessage message = new TextMessage(json);
        for (WebSocketSession session : Set.copyOf(sessions)) {
            if (!session.isOpen()) {
                sessions.remove(session);
                continue;
            }
            try {
                synchronized (session) {
                    session.sendMessage(message);
                }
            } catch (IOException exception) {
                log.warn("Failed to send message to overlay client {}", session.getId(), exception);
                sessions.remove(session);
            }
        }
    }
}
