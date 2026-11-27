package com.obs.overlay.service.danmaku;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 斗鱼直播间 TCP（STT 协议）弹幕适配器。
 *
 * <p>默认连接稳定代理节点 {@code danmuproxy.douyu.com:8601}，支持自动故障转移备选端口
 * （{@code 8601/8602/12601/12602}）及自定义 host/port 配置，支持登录入组、45 秒心跳保活、
 * 服务端错误帧识别与 {@code chatmsg}/{@code dgb} 报文解析。
 */
@Component
public class DouyuDanmakuClient implements DanmakuClient {

    private static final Logger log = LoggerFactory.getLogger(DouyuDanmakuClient.class);

    public static final String DEFAULT_HOST = "danmuproxy.douyu.com";
    public static final int DEFAULT_PORT = 8601;
    public static final List<Integer> FALLBACK_PORTS = List.of(8601, 8602, 12601, 12602);

    private static final short CLIENT_TO_SERVER_TYPE = 689;
    private static final long HEARTBEAT_INTERVAL_SECONDS = 45L;
    private static final int CONNECT_TIMEOUT_MILLIS = 8_000;
    private static final int MAX_FRAME_SIZE = 1024 * 1024;

    private volatile String host;
    private volatile int port;
    private final ScheduledExecutorService heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "douyu-danmaku-heartbeat");
        thread.setDaemon(true);
        return thread;
    });

    private final AtomicLong sessionGeneration = new AtomicLong(0);
    private final Object writeLock = new Object();

    private volatile Socket socket;
    private volatile Thread readerThread;
    private volatile ScheduledFuture<?> heartbeatTask;
    private volatile boolean connected;
    private volatile String roomId = "";
    private volatile DanmakuListener listener;

    @Autowired
    public DouyuDanmakuClient() {
        this(DEFAULT_HOST, DEFAULT_PORT);
    }

    public DouyuDanmakuClient(String host, int port) {
        this.host = (host == null || host.isBlank()) ? DEFAULT_HOST : host.trim();
        this.port = port > 0 ? port : DEFAULT_PORT;
    }

    /** 动态配置自定义斗鱼弹幕节点（host/port）。 */
    public void setEndpoint(String host, int port) {
        if (host != null && !host.isBlank()) {
            this.host = host.trim();
        }
        if (port > 0 && port <= 65535) {
            this.port = port;
        }
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    /** 构造候选连接地址列表：优先主 host:port，默认节点自动追加备选端口。 */
    public List<InetSocketAddress> candidateEndpoints() {
        String targetHost = this.host;
        int primaryPort = this.port;
        Set<Integer> ports = new LinkedHashSet<>();
        ports.add(primaryPort);
        if (DEFAULT_HOST.equalsIgnoreCase(targetHost)) {
            ports.addAll(FALLBACK_PORTS);
        }
        List<InetSocketAddress> addresses = new ArrayList<>(ports.size());
        for (int candidatePort : ports) {
            addresses.add(InetSocketAddress.createUnresolved(targetHost, candidatePort));
        }
        return addresses;
    }

    @Override
    public String platform() {
        return "douyu";
    }

    @Override
    public Set<String> aliases() {
        return Set.of("斗鱼");
    }

    @Override
    public synchronized void connect(String roomId, DanmakuListener listener) {
        String normalizedRoomId = parseRoomId(roomId);
        disconnectInternal(false);

        long generation = sessionGeneration.incrementAndGet();
        this.roomId = normalizedRoomId;
        this.listener = listener;
        this.connected = false;
        if (listener != null) {
            listener.onRoomResolved(platform(), normalizedRoomId, normalizedRoomId);
        }

        Thread worker = new Thread(() -> runSessionLoop(generation, normalizedRoomId, listener),
                "douyu-danmaku-reader-" + normalizedRoomId);
        worker.setDaemon(true);
        this.readerThread = worker;
        worker.start();
    }

    @Override
    public synchronized void disconnect() {
        disconnectInternal(true);
    }

    private void disconnectInternal(boolean notifyManualDisconnect) {
        sessionGeneration.incrementAndGet();
        boolean wasConnected = this.connected;
        String previousRoomId = this.roomId;
        DanmakuListener previousListener = this.listener;

        this.connected = false;
        this.listener = null;
        cancelHeartbeat();

        Socket currentSocket = this.socket;
        this.socket = null;
        closeQuietly(currentSocket);

        Thread currentReader = this.readerThread;
        this.readerThread = null;
        if (currentReader != null && currentReader != Thread.currentThread()) {
            currentReader.interrupt();
        }

        if (notifyManualDisconnect && wasConnected && previousListener != null) {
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

    private void runSessionLoop(long generation, String targetRoomId, DanmakuListener callback) {
        Socket activeSocket = null;
        String connectedNode = host + ":" + port;
        try {
            ConnectResult connectResult = openSocketWithFallback(generation);
            if (connectResult == null || generation != sessionGeneration.get()) {
                if (connectResult != null) {
                    closeQuietly(connectResult.socket());
                }
                return;
            }
            activeSocket = connectResult.socket();
            connectedNode = connectResult.nodeLabel();
            this.socket = activeSocket;
            this.connected = true;

            sendStt(activeSocket, "type@=loginreq/roomid@=" + targetRoomId + "/");
            sendStt(activeSocket, "type@=joingroup/rid@=" + targetRoomId + "/gid@=-9999/");
            startHeartbeat(generation, activeSocket);

            if (callback != null) {
                callback.onConnected(platform(), targetRoomId);
            }
            log.info("[DouyuDanmaku] Connected to room {} via {}", targetRoomId, connectedNode);

            DataInputStream input = new DataInputStream(activeSocket.getInputStream());
            while (generation == sessionGeneration.get() && !activeSocket.isClosed()) {
                byte[] lengthBytes = new byte[4];
                input.readFully(lengthBytes);
                int frameLength = ByteBuffer.wrap(lengthBytes).order(ByteOrder.LITTLE_ENDIAN).getInt();
                if (frameLength <= 8 || frameLength > MAX_FRAME_SIZE) {
                    throw new IOException("收到非法斗鱼报文长度: " + frameLength);
                }
                byte[] frameBody = new byte[frameLength];
                input.readFully(frameBody);

                // frameBody: [4B duplicate length][2B msgType][2B reserved][payload...][\0]
                int payloadLength = frameLength - 8;
                if (payloadLength > 0 && frameBody[frameLength - 1] == 0) {
                    payloadLength--;
                }
                if (payloadLength > 0) {
                    String stt = new String(frameBody, 8, payloadLength, StandardCharsets.UTF_8);
                    Optional<String> serverError = extractServerError(stt);
                    if (serverError.isPresent()) {
                        handleUnexpectedDisconnect(generation, targetRoomId, callback,
                                serverError.get(), new IOException(serverError.get()), false);
                        return;
                    }
                    if (callback != null) {
                        parseSttMessage(stt).ifPresent(callback::onMessage);
                    }
                }
            }
        } catch (EOFException eof) {
            handleUnexpectedDisconnect(generation, targetRoomId, callback,
                    "斗鱼弹幕连接被远端关闭 (" + connectedNode + ", room=" + targetRoomId + ")", eof, true);
        } catch (Exception exception) {
            String detail = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
            handleUnexpectedDisconnect(generation, targetRoomId, callback,
                    "斗鱼弹幕连接异常 (" + connectedNode + "): " + detail, exception, true);
        } finally {
            if (generation == sessionGeneration.get()) {
                this.connected = false;
                cancelHeartbeat();
            }
            closeQuietly(activeSocket);
        }
    }

    private record ConnectResult(Socket socket, String nodeLabel) {}

    private ConnectResult openSocketWithFallback(long generation) throws IOException {
        List<InetSocketAddress> candidates = candidateEndpoints();
        List<String> failureDetails = new ArrayList<>();
        IOException lastException = null;

        for (InetSocketAddress candidate : candidates) {
            if (generation != sessionGeneration.get()) {
                return null;
            }
            String nodeLabel = candidate.getHostString() + ":" + candidate.getPort();
            Socket attemptSocket = new Socket();
            try {
                attemptSocket.connect(new InetSocketAddress(candidate.getHostString(), candidate.getPort()), CONNECT_TIMEOUT_MILLIS);
                return new ConnectResult(attemptSocket, nodeLabel);
            } catch (IOException exception) {
                closeQuietly(attemptSocket);
                lastException = exception;
                String msg = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
                failureDetails.add(nodeLabel + " (" + msg + ")");
                log.warn("[DouyuDanmaku] Node {} failed: {}", nodeLabel, msg);
            }
        }
        throw new IOException("全部斗鱼节点连接失败: " + String.join("; ", failureDetails), lastException);
    }

    private void handleUnexpectedDisconnect(long generation, String targetRoomId,
                                            DanmakuListener callback, String reason,
                                            Throwable error, boolean shouldReconnect) {
        if (generation != sessionGeneration.get()) {
            return;
        }
        this.connected = false;
        cancelHeartbeat();
        if (callback != null) {
            if (error != null) {
                callback.onError(platform(), targetRoomId, error);
            }
            callback.onDisconnected(platform(), targetRoomId, reason, shouldReconnect);
        }
    }

    private void startHeartbeat(long generation, Socket activeSocket) {
        cancelHeartbeat();
        heartbeatTask = heartbeatScheduler.scheduleAtFixedRate(() -> {
            if (generation != sessionGeneration.get() || !connected) {
                return;
            }
            try {
                sendStt(activeSocket, "type@=mrkl/");
            } catch (IOException exception) {
                log.debug("[DouyuDanmaku] Heartbeat failed: {}", exception.getMessage());
            }
        }, HEARTBEAT_INTERVAL_SECONDS, HEARTBEAT_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    private void cancelHeartbeat() {
        ScheduledFuture<?> current = this.heartbeatTask;
        this.heartbeatTask = null;
        if (current != null) {
            current.cancel(false);
        }
    }

    private void sendStt(Socket activeSocket, String sttPayload) throws IOException {
        byte[] packet = encodePacket(sttPayload);
        synchronized (writeLock) {
            OutputStream output = activeSocket.getOutputStream();
            output.write(packet);
            output.flush();
        }
    }

    private static String parseRoomId(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            throw new IllegalArgumentException("Douyu roomId is required");
        }
        String trimmed = roomId.trim();
        if (!trimmed.matches("\\d+")) {
            throw new IllegalArgumentException("Douyu roomId must be numeric: " + roomId);
        }
        return trimmed;
    }

    /** 识别斗鱼服务端返回的 {@code type@=error/} 帧并构造清晰诊断文本。 */
    public static Optional<String> extractServerError(String stt) {
        if (stt == null || stt.isBlank()) {
            return Optional.empty();
        }
        Map<String, String> fields = decodeSttFields(stt);
        if (!"error".equals(fields.get("type"))) {
            return Optional.empty();
        }
        String code = fields.getOrDefault("code", "unknown");
        return Optional.of("斗鱼弹幕服务端拒绝连接 (error code=" + code + ")，请确认房间号是否正确");
    }

    /** 按斗鱼 TCP STT 帧规范打包。 */
    public static byte[] encodePacket(String sttPayload) {
        byte[] payloadBytes = (sttPayload == null ? "" : sttPayload).getBytes(StandardCharsets.UTF_8);
        int bodyLength = 4 + 2 + 2 + payloadBytes.length + 1;
        ByteBuffer buffer = ByteBuffer.allocate(4 + bodyLength).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(bodyLength);
        buffer.putInt(bodyLength);
        buffer.putShort(CLIENT_TO_SERVER_TYPE);
        buffer.putShort((short) 0);
        buffer.put(payloadBytes);
        buffer.put((byte) 0);
        return buffer.array();
    }

    /** 解析斗鱼 STT 键值报文为统一弹幕模型。 */
    public static Optional<DanmakuMessage> parseSttMessage(String stt) {
        if (stt == null || stt.isBlank()) {
            return Optional.empty();
        }
        Map<String, String> fields = decodeSttFields(stt);
        String type = fields.getOrDefault("type", "");
        if ("chatmsg".equals(type)) {
            String content = fields.getOrDefault("txt", "");
            if (content.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new DanmakuMessage(
                    fields.getOrDefault("uid", ""),
                    fields.getOrDefault("nn", ""),
                    formatAvatarUrl(fields.getOrDefault("ic", "")),
                    content,
                    fields.getOrDefault("bnn", ""),
                    parseInt(fields.get("bl"), parseInt(fields.get("level"), 0)),
                    false
            ));
        }
        if ("dgb".equals(type)) {
            String giftId = fields.getOrDefault("gfid", "");
            int count = Math.max(1, parseInt(fields.get("gfcnt"), 1));
            String content = giftId.isEmpty() ? "送出礼物 x" + count : "送出礼物#" + giftId + " x" + count;
            return Optional.of(new DanmakuMessage(
                    fields.getOrDefault("uid", ""),
                    fields.getOrDefault("nn", ""),
                    formatAvatarUrl(fields.getOrDefault("ic", "")),
                    content,
                    fields.getOrDefault("bnn", ""),
                    parseInt(fields.get("bl"), parseInt(fields.get("level"), 0)),
                    true
            ));
        }
        return Optional.empty();
    }

    /** 解析 STT 的 {@code key@=value/} 键值对，并按规范反转义 {@code @S -> /} 与 {@code @A -> @}。 */
    public static Map<String, String> decodeSttFields(String stt) {
        Map<String, String> fields = new LinkedHashMap<>();
        if (stt == null || stt.isBlank()) {
            return fields;
        }
        String[] entries = stt.split("/");
        for (String entry : entries) {
            if (entry.isEmpty()) {
                continue;
            }
            int separator = entry.indexOf("@=");
            if (separator <= 0) {
                continue;
            }
            String key = unescapeStt(entry.substring(0, separator));
            String value = unescapeStt(entry.substring(separator + 2));
            fields.put(key, value);
        }
        return fields;
    }

    private static String unescapeStt(String value) {
        return value.replace("@S", "/").replace("@A", "@");
    }

    private static String formatAvatarUrl(String icon) {
        if (icon == null || icon.isBlank()) {
            return "";
        }
        if (icon.startsWith("http://") || icon.startsWith("https://")) {
            return icon;
        }
        return "https://apic.douyucdn.cn/upload/" + icon + "_middle.jpg";
    }

    private static int parseInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private static void closeQuietly(Socket target) {
        if (target == null) {
            return;
        }
        try {
            target.close();
        } catch (IOException ignored) {
        }
    }

    @PreDestroy
    public void destroy() {
        disconnectInternal(false);
        heartbeatScheduler.shutdownNow();
    }
}
