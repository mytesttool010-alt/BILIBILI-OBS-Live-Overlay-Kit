package com.obs.overlay.service.danmaku;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.brotli.dec.BrotliInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * B 站直播间 WebSocket 弹幕协议适配器（支持短号解析、WBI 签名、动态弹幕节点、buvid3/Cookie 鉴权与 zlib/Brotli 解压）。
 *
 * <p>连接握手流程：
 * <ol>
 *   <li>调用 {@code /room/v1/Room/room_init?id={roomId}} 将短房间号解析为真实 {@code room_id}（网络异常时日志告警并回退）。</li>
 *   <li>从可选浏览器 Cookie 提取 {@code buvid3}，缺失时自动请求 {@code /x/frontend/finger/spi} 获取 {@code b_3}。</li>
 *   <li>请求 {@code /x/web-interface/nav} 计算 WBI {@code mixin_key}，对 {@code getDanmuInfo} 进行 {@code w_rid/wts} 签名。</li>
 *   <li>调用 {@code /xlive/web-room/v1/index/getDanmuInfo?id={realRoomId}&type=0} 动态获取 {@code token} 与 {@code host_list} 优先 wss 节点。</li>
 *   <li>建立 WebSocket 后发送完整 {@code op=7} 认证包（{@code uid}、真实 {@code roomid}、{@code protover=3}、{@code buvid}、{@code key=token}），校验 {@code op=8} 认证回执并启动 30 秒心跳。</li>
 * </ol>
 *
 * <p>可选配置项 {@code cookie} 应填入 B 站浏览器 Cookie（含 {@code buvid3} / {@code SESSDATA}，非推流密钥）以解除风控与用户名脱敏；本类严禁在日志中打印明文 Cookie。
 */
@Component
public class BilibiliDanmakuClient implements DanmakuClient {

    private static final Logger log = LoggerFactory.getLogger(BilibiliDanmakuClient.class);

    public static final URI DEFAULT_ENDPOINT = URI.create("wss://broadcastlv.chat.bilibili.com:443/sub");
    public static final String ROOM_INIT_URL = "https://api.live.bilibili.com/room/v1/Room/room_init?id=";
    public static final String DANMU_INFO_URL = "https://api.live.bilibili.com/xlive/web-room/v1/index/getDanmuInfo";
    public static final String WBI_NAV_URL = "https://api.bilibili.com/x/web-interface/nav";
    public static final String FINGER_SPI_URL = "https://api.bilibili.com/x/frontend/finger/spi";

    public static final String BROWSER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String LIVE_ORIGIN = "https://live.bilibili.com";
    private static final String MAIN_ORIGIN = "https://www.bilibili.com";

    public static final int HEADER_LENGTH = 16;
    public static final int PROTO_PLAIN_JSON = 0;
    public static final int PROTO_HEARTBEAT_OR_AUTH = 1;
    public static final int PROTO_ZLIB = 2;
    public static final int PROTO_BROTLI = 3;
    public static final int OP_HEARTBEAT = 2;
    public static final int OP_HEARTBEAT_REPLY = 3;
    public static final int OP_MESSAGE = 5;
    public static final int OP_AUTH = 7;
    public static final int OP_AUTH_REPLY = 8;

    private static final long HEARTBEAT_INTERVAL_SECONDS = 30L;
    private static final long AUTH_REPLY_TIMEOUT_SECONDS = 10L;
    private static final long WBI_CACHE_TTL_MILLIS = 30L * 60L * 1000L;
    private static final long SPI_CACHE_TTL_MILLIS = 12L * 60L * 60L * 1000L;

    /** B 站官方 WBI mixin_key 置换表（取前 32 位）。 */
    private static final int[] WBI_MIXIN_KEY_ENC_TAB = {
            46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
            27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
            37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
            22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52
    };

    /** 便于单元测试替换底层 HTTP GET 调用的函数式抽象。 */
    @FunctionalInterface
    interface HttpGetTransport {
        HttpGetResult get(String url, Map<String, String> headers) throws IOException, InterruptedException;
    }

    record HttpGetResult(int statusCode, String body) {}

    /** getDanmuInfo 解析出的认证令牌与候选 wss 节点列表。 */
    public record DanmuInfo(String token, List<URI> wssEndpoints) {}

    /** 完整握手准备结果（真实房间号 + uid + buvid3 + token + 节点列表）。 */
    public record HandshakeContext(
            long inputRoomId,
            long realRoomId,
            long uid,
            String buvid,
            String token,
            List<URI> wssEndpoints
    ) {}

    /** 区分是否允许自动重连的握手异常（风控/房间不存在/凭证被拒不应无限静默重连）。 */
    public static final class BilibiliHandshakeException extends RuntimeException {
        private final boolean retryable;

        public BilibiliHandshakeException(String message, boolean retryable) {
            super(message);
            this.retryable = retryable;
        }

        public BilibiliHandshakeException(String message, boolean retryable, Throwable cause) {
            super(message, cause);
            this.retryable = retryable;
        }

        public boolean isRetryable() {
            return retryable;
        }
    }

    private final ObjectMapper objectMapper;
    private final URI fallbackEndpoint;
    private final HttpClient httpClient;
    private final HttpGetTransport httpGetTransport;

    private final ExecutorService connectExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "bilibili-danmaku-handshake");
        thread.setDaemon(true);
        return thread;
    });
    private final ScheduledExecutorService heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "bilibili-danmaku-heartbeat");
        thread.setDaemon(true);
        return thread;
    });

    private final AtomicLong sessionGeneration = new AtomicLong(0);
    private volatile WebSocket webSocket;
    private volatile ScheduledFuture<?> heartbeatTask;
    private volatile ScheduledFuture<?> authTimeoutTask;
    private volatile boolean connected;
    private volatile String roomId = "";
    private volatile String resolvedRoomId = "";
    private volatile DanmakuListener listener;

    /** 可选：B 站浏览器 Cookie（含 buvid3 / SESSDATA，严禁落明文日志）。 */
    private volatile String cookie = "";

    // WBI 与 spi 短期缓存
    private volatile String cachedWbiMixinKey = "";
    private volatile long cachedWbiExpiresAt = 0L;
    private volatile String cachedSpiBuvid3 = "";
    private volatile long cachedSpiExpiresAt = 0L;

    @Autowired
    public BilibiliDanmakuClient(ObjectMapper objectMapper) {
        this(objectMapper, DEFAULT_ENDPOINT);
    }

    public BilibiliDanmakuClient(ObjectMapper objectMapper, URI fallbackEndpoint) {
        this.objectMapper = objectMapper;
        this.fallbackEndpoint = fallbackEndpoint == null ? DEFAULT_ENDPOINT : fallbackEndpoint;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.httpGetTransport = this::executeDefaultHttpGet;
    }

    BilibiliDanmakuClient(ObjectMapper objectMapper, URI fallbackEndpoint, HttpGetTransport httpGetTransport) {
        this.objectMapper = objectMapper;
        this.fallbackEndpoint = fallbackEndpoint == null ? DEFAULT_ENDPOINT : fallbackEndpoint;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        this.httpGetTransport = httpGetTransport;
    }

    @Override
    public String platform() {
        return "bilibili";
    }

    @Override
    public Set<String> aliases() {
        return Set.of("bili", "b站");
    }

    @Override
    public void setCookie(String cookie) {
        String normalized = cookie == null ? "" : cookie.trim();
        this.cookie = normalized;
        // 凭证变更后刷新 WBI 缓存，避免匿名态/登录态混用
        this.cachedWbiMixinKey = "";
        this.cachedWbiExpiresAt = 0L;
        log.info("[BilibiliDanmaku] Updated optional browser cookie (configured={}, hasSESSDATA={}, hasBuvid3={}, hasUid={})",
                !normalized.isEmpty(),
                !extractCookieValue(normalized, "SESSDATA").isEmpty(),
                !extractCookieValue(normalized, "buvid3").isEmpty(),
                extractUidFromCookie(normalized) > 0);
    }

    @Override
    public boolean hasCookie() {
        return !this.cookie.isEmpty();
    }

    @Override
    public synchronized void connect(String roomId, DanmakuListener listener) {
        long numericRoomId = parseRoomId(roomId);
        disconnectInternal(false);

        long generation = sessionGeneration.incrementAndGet();
        String inputRoomStr = String.valueOf(numericRoomId);
        this.roomId = inputRoomStr;
        this.resolvedRoomId = inputRoomStr;
        this.listener = listener;
        this.connected = false;

        connectExecutor.submit(() -> performHandshakeAndConnect(generation, numericRoomId, listener));
    }

    @Override
    public synchronized void disconnect() {
        disconnectInternal(true);
    }

    private void disconnectInternal(boolean notifyManualDisconnect) {
        sessionGeneration.incrementAndGet();
        boolean wasConnected = this.connected;
        String previousRoomId = this.resolvedRoomId.isEmpty() ? this.roomId : this.resolvedRoomId;
        DanmakuListener previousListener = this.listener;

        this.connected = false;
        this.listener = null;
        cancelHeartbeat();
        cancelAuthTimeout();

        WebSocket currentSocket = this.webSocket;
        this.webSocket = null;
        if (currentSocket != null) {
            try {
                currentSocket.sendClose(WebSocket.NORMAL_CLOSURE, "disconnect")
                        .orTimeout(1, TimeUnit.SECONDS)
                        .exceptionally(ex -> {
                            currentSocket.abort();
                            return null;
                        });
            } catch (Exception exception) {
                currentSocket.abort();
            }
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

    @Override
    public String resolvedRoomId() {
        return resolvedRoomId;
    }

    // -------------------------------------------------------------------------
    // 1. 完整握手准备（room_init -> buvid3 -> WBI nav -> getDanmuInfo -> wss）
    // -------------------------------------------------------------------------

    private void performHandshakeAndConnect(long generation, long inputRoomId, DanmakuListener callback) {
        String inputRoomStr = String.valueOf(inputRoomId);
        try {
            HandshakeContext ctx = prepareHandshake(inputRoomId, callback);
            if (generation != sessionGeneration.get()) {
                return;
            }
            this.resolvedRoomId = String.valueOf(ctx.realRoomId());
            connectToCandidates(generation, ctx, 0, callback, new ArrayList<>());
        } catch (BilibiliHandshakeException handshakeEx) {
            if (generation != sessionGeneration.get()) {
                return;
            }
            String activeRoom = this.resolvedRoomId.isEmpty() ? inputRoomStr : this.resolvedRoomId;
            log.warn("[BilibiliDanmaku] Handshake failed for room {} (retryable={}): {}",
                    activeRoom, handshakeEx.isRetryable(), handshakeEx.getMessage());
            if (callback != null) {
                callback.onError(platform(), activeRoom, handshakeEx);
                callback.onDisconnected(platform(), activeRoom, handshakeEx.getMessage(), handshakeEx.isRetryable());
            }
        } catch (Exception exception) {
            if (generation != sessionGeneration.get()) {
                return;
            }
            String activeRoom = this.resolvedRoomId.isEmpty() ? inputRoomStr : this.resolvedRoomId;
            String message = "B站弹幕握手异常: " + (exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage());
            log.warn("[BilibiliDanmaku] Unexpected handshake failure for room {}: {}", activeRoom, message);
            if (callback != null) {
                callback.onError(platform(), activeRoom, exception);
                callback.onDisconnected(platform(), activeRoom, message, true);
            }
        }
    }

    /** 执行 B 站弹幕连接前的所有 HTTP 鉴权与节点发现步骤（可供单元测试直接验证）。 */
    HandshakeContext prepareHandshake(long inputRoomId, DanmakuListener callback) {
        String currentCookie = this.cookie;

        // 1. 短号解析为真实 room_id
        long realRoomId = resolveRealRoomId(inputRoomId, currentCookie);
        this.resolvedRoomId = String.valueOf(realRoomId);
        if (callback != null) {
            callback.onRoomResolved(platform(), String.valueOf(inputRoomId), String.valueOf(realRoomId));
        }

        // 2. 获取 buvid3（优先从 Cookie 提取，缺失时自动请求 /x/frontend/finger/spi）
        String buvid = resolveBuvid3(currentCookie);
        String effectiveCookie = buildEffectiveCookie(currentCookie, buvid);
        long uid = extractUidFromCookie(currentCookie);

        // 3. 拉取 /x/web-interface/nav 计算 WBI mixin_key（失败时仍尝试不带 WBI 签名或上报原因）
        String wbiMixinKey = resolveWbiMixinKey(effectiveCookie);

        // 4. 调用 getDanmuInfo 获取 token 与优先 wss host_list
        DanmuInfo danmuInfo = fetchDanmuInfo(realRoomId, effectiveCookie, wbiMixinKey);

        return new HandshakeContext(inputRoomId, realRoomId, uid, buvid, danmuInfo.token(), danmuInfo.wssEndpoints());
    }

    private long resolveRealRoomId(long inputRoomId, String currentCookie) {
        String url = ROOM_INIT_URL + inputRoomId;
        Map<String, String> headers = buildBrowserHeaders(LIVE_ORIGIN + "/", LIVE_ORIGIN, currentCookie);
        try {
            HttpGetResult result = httpGetTransport.get(url, headers);
            if (result.statusCode() < 200 || result.statusCode() >= 300 || result.body() == null || result.body().isBlank()) {
                log.warn("[BilibiliDanmaku] room_init HTTP {} for room {}, falling back to input roomId",
                        result.statusCode(), inputRoomId);
                return inputRoomId;
            }
            JsonNode root = objectMapper.readTree(result.body());
            int code = root.path("code").asInt(-1);
            if (code == 0) {
                long realId = root.path("data").path("room_id").asLong(0);
                if (realId > 0) {
                    if (realId != inputRoomId) {
                        log.info("[BilibiliDanmaku] Resolved short roomId {} -> real room_id {}", inputRoomId, realId);
                    }
                    return realId;
                }
                log.warn("[BilibiliDanmaku] room_init returned empty room_id for {}, falling back to input roomId", inputRoomId);
                return inputRoomId;
            }
            String apiMsg = root.path("message").asText(root.path("msg").asText("房间不存在"));
            throw new BilibiliHandshakeException(
                    "B站房间号解析失败 (room_init code=" + code + "): " + apiMsg, false);
        } catch (BilibiliHandshakeException handshakeEx) {
            throw handshakeEx;
        } catch (Exception exception) {
            log.warn("[BilibiliDanmaku] room_init request failed for room {} ({}), falling back to input roomId",
                    inputRoomId, exception.getMessage());
            return inputRoomId;
        }
    }

    private String resolveBuvid3(String currentCookie) {
        String fromCookie = extractCookieValue(currentCookie, "buvid3");
        if (!fromCookie.isEmpty()) {
            return fromCookie;
        }
        long now = System.currentTimeMillis();
        if (!cachedSpiBuvid3.isEmpty() && now < cachedSpiExpiresAt) {
            return cachedSpiBuvid3;
        }
        Map<String, String> headers = buildBrowserHeaders(MAIN_ORIGIN + "/", MAIN_ORIGIN, currentCookie);
        try {
            HttpGetResult result = httpGetTransport.get(FINGER_SPI_URL, headers);
            if (result.statusCode() >= 200 && result.statusCode() < 300 && result.body() != null) {
                JsonNode root = objectMapper.readTree(result.body());
                if (root.path("code").asInt(-1) == 0) {
                    String b3 = root.path("data").path("b_3").asText("").trim();
                    if (!b3.isEmpty()) {
                        cachedSpiBuvid3 = b3;
                        cachedSpiExpiresAt = now + SPI_CACHE_TTL_MILLIS;
                        log.info("[BilibiliDanmaku] Fetched buvid3 via finger/spi successfully");
                        return b3;
                    }
                }
            }
            log.warn("[BilibiliDanmaku] finger/spi did not return b_3 (HTTP {}); proceeding without auto buvid3",
                    result.statusCode());
        } catch (Exception exception) {
            log.warn("[BilibiliDanmaku] Failed to fetch buvid3 from finger/spi: {}", exception.getMessage());
        }
        return "";
    }

    private String resolveWbiMixinKey(String effectiveCookie) {
        long now = System.currentTimeMillis();
        if (!cachedWbiMixinKey.isEmpty() && now < cachedWbiExpiresAt) {
            return cachedWbiMixinKey;
        }
        Map<String, String> headers = buildBrowserHeaders(MAIN_ORIGIN + "/", MAIN_ORIGIN, effectiveCookie);
        try {
            HttpGetResult result = httpGetTransport.get(WBI_NAV_URL, headers);
            if (result.statusCode() >= 200 && result.statusCode() < 300 && result.body() != null) {
                JsonNode root = objectMapper.readTree(result.body());
                JsonNode wbiImg = root.path("data").path("wbi_img");
                String imgUrl = wbiImg.path("img_url").asText("");
                String subUrl = wbiImg.path("sub_url").asText("");
                String mixinKey = computeWbiMixinKey(imgUrl, subUrl);
                if (!mixinKey.isEmpty()) {
                    cachedWbiMixinKey = mixinKey;
                    cachedWbiExpiresAt = now + WBI_CACHE_TTL_MILLIS;
                    return mixinKey;
                }
            }
            log.warn("[BilibiliDanmaku] Failed to obtain WBI keys from /x/web-interface/nav (HTTP {})", result.statusCode());
        } catch (Exception exception) {
            log.warn("[BilibiliDanmaku] WBI nav fetch failed: {}", exception.getMessage());
        }
        return "";
    }

    private DanmuInfo fetchDanmuInfo(long realRoomId, String effectiveCookie, String wbiMixinKey) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("id", String.valueOf(realRoomId));
        params.put("type", "0");

        String query = (wbiMixinKey != null && !wbiMixinKey.isEmpty())
                ? signWbiParams(params, wbiMixinKey, System.currentTimeMillis() / 1000L)
                : ("id=" + realRoomId + "&type=0");
        String url = DANMU_INFO_URL + "?" + query;
        Map<String, String> headers = buildBrowserHeaders(LIVE_ORIGIN + "/" + realRoomId, LIVE_ORIGIN, effectiveCookie);

        HttpGetResult result;
        try {
            result = httpGetTransport.get(url, headers);
        } catch (Exception exception) {
            throw new BilibiliHandshakeException(
                    "请求 B 站 getDanmuInfo 网络失败: " + exception.getMessage(), true, exception);
        }

        if (result.statusCode() == 412 || result.statusCode() == 403) {
            throw new BilibiliHandshakeException(
                    "B站 getDanmuInfo 触发风控拦截 (HTTP " + result.statusCode()
                            + ")，请在控制台填入浏览器 Cookie（含 buvid3 / SESSDATA）后重试", false);
        }
        if (result.statusCode() < 200 || result.statusCode() >= 300 || result.body() == null || result.body().isBlank()) {
            boolean retryable = result.statusCode() >= 500 || result.statusCode() == 429;
            throw new BilibiliHandshakeException(
                    "获取 B 站弹幕连接信息失败 (getDanmuInfo HTTP " + result.statusCode() + ")", retryable);
        }

        try {
            JsonNode root = objectMapper.readTree(result.body());
            int code = root.path("code").asInt(-1);
            if (code != 0) {
                String apiMsg = root.path("message").asText(root.path("msg").asText("未知错误"));
                if (code == -352) {
                    throw new BilibiliHandshakeException(
                            "B站弹幕接口触发风控 (-352: " + apiMsg + ")，请在控制台填入浏览器 Cookie（含 buvid3 / SESSDATA）后重试",
                            false);
                }
                if (code == -101 || code == -400 || code == -403 || code == 19002003) {
                    throw new BilibiliHandshakeException(
                            "B站弹幕鉴权失败 (getDanmuInfo code=" + code + ": " + apiMsg
                                    + ")，请检查房间号或填入浏览器 Cookie（含 buvid3 / SESSDATA）",
                            false);
                }
                throw new BilibiliHandshakeException(
                        "获取 B 站弹幕连接信息失败 (getDanmuInfo code=" + code + "): " + apiMsg, false);
            }

            JsonNode data = root.path("data");
            String token = data.path("token").asText("").trim();
            if (token.isEmpty()) {
                throw new BilibiliHandshakeException(
                        "B站 getDanmuInfo 未返回有效认证 token，请在控制台填入浏览器 Cookie（含 buvid3 / SESSDATA）后重试",
                        false);
            }

            List<URI> endpoints = parseWssHostList(data.path("host_list"));
            if (endpoints.isEmpty()) {
                endpoints = List.of(fallbackEndpoint);
            }
            return new DanmuInfo(token, endpoints);
        } catch (BilibiliHandshakeException handshakeEx) {
            throw handshakeEx;
        } catch (Exception exception) {
            throw new BilibiliHandshakeException(
                    "解析 B 站 getDanmuInfo 响应失败: " + exception.getMessage(), false, exception);
        }
    }

    private void connectToCandidates(long generation, HandshakeContext ctx, int index,
                                     DanmakuListener callback, List<String> errors) {
        if (generation != sessionGeneration.get()) {
            return;
        }
        String realRoomStr = String.valueOf(ctx.realRoomId());
        List<URI> endpoints = ctx.wssEndpoints();
        if (index >= endpoints.size()) {
            String summary = errors.isEmpty()
                    ? "无可用 B 站弹幕 wss 节点"
                    : "B站全部弹幕 wss 节点连接失败: " + String.join("; ", errors);
            log.warn("[BilibiliDanmaku] {}", summary);
            if (callback != null) {
                callback.onError(platform(), realRoomStr, new IOException(summary));
                callback.onDisconnected(platform(), realRoomStr, summary, true);
            }
            return;
        }

        URI targetUri = endpoints.get(index);
        log.info("[BilibiliDanmaku] Connecting room {} to node {}/{} ({})",
                realRoomStr, index + 1, endpoints.size(), targetUri);

        BilibiliWsListener wsListener = new BilibiliWsListener(generation, realRoomStr, callback);
        httpClient.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .header("User-Agent", BROWSER_USER_AGENT)
                .header("Origin", LIVE_ORIGIN)
                .buildAsync(targetUri, wsListener)
                .whenComplete((ws, error) -> {
                    if (generation != sessionGeneration.get()) {
                        if (ws != null) {
                            ws.abort();
                        }
                        return;
                    }
                    if (error != null) {
                        Throwable cause = error.getCause() != null ? error.getCause() : error;
                        String nodeErr = targetUri.getHost() + ":" + targetUri.getPort() + " (" + cause.getMessage() + ")";
                        errors.add(nodeErr);
                        log.warn("[BilibiliDanmaku] Node {} failed for room {}: {}", targetUri, realRoomStr, cause.getMessage());
                        connectToCandidates(generation, ctx, index + 1, callback, errors);
                        return;
                    }

                    this.webSocket = ws;
                    sendAuthPacket(ws, ctx);
                    scheduleAuthReplyTimeout(generation, realRoomStr, ws, wsListener, callback);
                });
    }

    private void scheduleAuthReplyTimeout(long generation, String realRoomStr, WebSocket ws,
                                          BilibiliWsListener wsListener, DanmakuListener callback) {
        cancelAuthTimeout();
        authTimeoutTask = heartbeatScheduler.schedule(() -> {
            if (generation != sessionGeneration.get() || wsListener.isAuthConfirmed()) {
                return;
            }
            String reason = "B站弹幕认证超时（10 秒内未收到 op=8 回执），可能受风控限制，建议填入浏览器 Cookie 后重试";
            log.warn("[BilibiliDanmaku] {}", reason);
            this.connected = false;
            try {
                ws.abort();
            } catch (Exception ignored) {
            }
            if (callback != null) {
                callback.onError(platform(), realRoomStr, new IOException(reason));
                callback.onDisconnected(platform(), realRoomStr, reason, true);
            }
        }, AUTH_REPLY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private void cancelAuthTimeout() {
        ScheduledFuture<?> current = this.authTimeoutTask;
        this.authTimeoutTask = null;
        if (current != null) {
            current.cancel(false);
        }
    }

    private void sendAuthPacket(WebSocket ws, HandshakeContext ctx) {
        try {
            Map<String, Object> auth = buildAuthPayload(ctx.uid(), ctx.realRoomId(), ctx.buvid(), ctx.token());
            byte[] payload = objectMapper.writeValueAsBytes(auth);
            ws.sendBinary(ByteBuffer.wrap(encodePacket(PROTO_HEARTBEAT_OR_AUTH, OP_AUTH, payload)), true);
        } catch (Exception exception) {
            log.warn("[BilibiliDanmaku] Failed to send op=7 auth packet for room {}", ctx.realRoomId(), exception);
        }
    }

    private void startHeartbeat(long generation, WebSocket ws) {
        cancelHeartbeat();
        byte[] heartbeatPacket = encodePacket(PROTO_HEARTBEAT_OR_AUTH, OP_HEARTBEAT,
                "[object Object]".getBytes(StandardCharsets.UTF_8));
        heartbeatTask = heartbeatScheduler.scheduleAtFixedRate(() -> {
            if (generation != sessionGeneration.get() || !connected) {
                return;
            }
            try {
                ws.sendBinary(ByteBuffer.wrap(heartbeatPacket), true);
            } catch (Exception exception) {
                log.debug("[BilibiliDanmaku] Heartbeat failed: {}", exception.getMessage());
            }
        }, 0L, HEARTBEAT_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    private void cancelHeartbeat() {
        ScheduledFuture<?> current = this.heartbeatTask;
        this.heartbeatTask = null;
        if (current != null) {
            current.cancel(false);
        }
    }

    // -------------------------------------------------------------------------
    // 2. HTTP / WBI / Cookie / 认证包构建工具（静态可测试）
    // -------------------------------------------------------------------------

    private HttpGetResult executeDefaultHttpGet(String url, Map<String, String> headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .GET();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                builder.header(entry.getKey(), entry.getValue());
            }
        }
        HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new HttpGetResult(response.statusCode(), response.body());
    }

    private static Map<String, String> buildBrowserHeaders(String referer, String origin, String effectiveCookie) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", BROWSER_USER_AGENT);
        headers.put("Referer", referer);
        headers.put("Origin", origin);
        headers.put("Accept", "application/json, text/plain, */*");
        headers.put("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
        if (effectiveCookie != null && !effectiveCookie.isBlank()) {
            headers.put("Cookie", effectiveCookie);
        }
        return headers;
    }

    /** 构造完整的 B 站 {@code op=7} 认证包 JSON 字段。 */
    public static Map<String, Object> buildAuthPayload(long uid, long realRoomId, String buvid, String token) {
        Map<String, Object> auth = new LinkedHashMap<>();
        auth.put("uid", Math.max(0L, uid));
        auth.put("roomid", realRoomId);
        auth.put("protover", PROTO_BROTLI);
        auth.put("buvid", buvid == null ? "" : buvid);
        auth.put("platform", "web");
        auth.put("type", 2);
        auth.put("key", token == null ? "" : token);
        return auth;
    }

    /** 解析 B 站 {@code host_list} 为优先可用的 {@code wss://host:wss_port/sub} 列表。 */
    public static List<URI> parseWssHostList(JsonNode hostList) {
        if (hostList == null || !hostList.isArray()) {
            return List.of();
        }
        Set<URI> unique = new LinkedHashSet<>();
        for (JsonNode item : hostList) {
            String host = item.path("host").asText("").trim();
            if (host.isEmpty()) {
                continue;
            }
            int wssPort = item.path("wss_port").asInt(443);
            if (wssPort <= 0) {
                wssPort = 443;
            }
            try {
                unique.add(URI.create("wss://" + host + ":" + wssPort + "/sub"));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return new ArrayList<>(unique);
    }

    /** 根据 {@code /x/web-interface/nav} 返回的 {@code img_url} 和 {@code sub_url} 计算 32 位 WBI {@code mixin_key}。 */
    public static String computeWbiMixinKey(String imgUrl, String subUrl) {
        String imgKey = extractUrlStem(imgUrl);
        String subKey = extractUrlStem(subUrl);
        String combined = imgKey + subKey;
        if (combined.length() < 64) {
            return "";
        }
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < 32; i++) {
            sb.append(combined.charAt(WBI_MIXIN_KEY_ENC_TAB[i]));
        }
        return sb.toString();
    }

    /** 按 B 站 WBI 规范对请求参数升序排序、过滤特殊字符并附加 {@code wts} 与 {@code w_rid}。 */
    public static String signWbiParams(Map<String, String> params, String mixinKey, long wtsSeconds) {
        TreeMap<String, String> sorted = new TreeMap<>();
        if (params != null) {
            for (Map.Entry<String, String> entry : params.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    sorted.put(entry.getKey(), entry.getValue());
                }
            }
        }
        sorted.put("wts", String.valueOf(wtsSeconds));

        StringBuilder query = new StringBuilder();
        for (Map.Entry<String, String> entry : sorted.entrySet()) {
            if (!query.isEmpty()) {
                query.append('&');
            }
            String cleanedValue = entry.getValue().replaceAll("[!'()*]", "");
            query.append(encodeRfc3986(entry.getKey()))
                    .append('=')
                    .append(encodeRfc3986(cleanedValue));
        }
        String wRid = md5Hex(query.toString() + mixinKey);
        return query + "&w_rid=" + wRid;
    }

    /** 从浏览器 Cookie 串中提取指定键的值（不打印日志）。 */
    public static String extractCookieValue(String rawCookie, String key) {
        if (rawCookie == null || rawCookie.isBlank() || key == null || key.isBlank()) {
            return "";
        }
        String[] segments = rawCookie.split(";");
        for (String segment : segments) {
            String trimmed = segment.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = trimmed.substring(0, eq).trim();
            if (name.equalsIgnoreCase(key)) {
                return trimmed.substring(eq + 1).trim();
            }
        }
        return "";
    }

    /** 从浏览器 Cookie 提取 {@code DedeUserID} 作为认证包 {@code uid}，未提供或非法时返回 0。 */
    public static long extractUidFromCookie(String rawCookie) {
        String rawUid = extractCookieValue(rawCookie, "DedeUserID");
        if (rawUid.isEmpty()) {
            return 0L;
        }
        try {
            long parsed = Long.parseLong(rawUid);
            return Math.max(0L, parsed);
        } catch (NumberFormatException exception) {
            return 0L;
        }
    }

    private static String buildEffectiveCookie(String userCookie, String buvid3) {
        String trimmedUser = userCookie == null ? "" : userCookie.trim();
        if (buvid3 == null || buvid3.isBlank()) {
            return trimmedUser;
        }
        if (!extractCookieValue(trimmedUser, "buvid3").isEmpty()) {
            return trimmedUser;
        }
        if (trimmedUser.isEmpty()) {
            return "buvid3=" + buvid3;
        }
        return trimmedUser.endsWith(";") ? (trimmedUser + " buvid3=" + buvid3) : (trimmedUser + "; buvid3=" + buvid3);
    }

    private static String extractUrlStem(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        int lastSlash = url.lastIndexOf('/');
        String filename = lastSlash >= 0 ? url.substring(lastSlash + 1) : url;
        int dot = filename.indexOf('.');
        return dot > 0 ? filename.substring(0, dot) : filename;
    }

    private static String encodeRfc3986(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("%7E", "~");
    }

    private static String md5Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("MD5 algorithm not available", exception);
        }
    }

    private static long parseRoomId(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            throw new IllegalArgumentException("Bilibili roomId is required");
        }
        try {
            long parsed = Long.parseLong(roomId.trim());
            if (parsed <= 0) {
                throw new IllegalArgumentException("Bilibili roomId must be a positive integer");
            }
            return parsed;
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("Bilibili roomId must be numeric: " + roomId);
        }
    }

    // -------------------------------------------------------------------------
    // 3. 二进制帧打包与解包（支持 protover=0 明文、protover=2 zlib、protover=3 Brotli）
    // -------------------------------------------------------------------------

    /** 按 B 站弹幕二进制帧格式打包（16 字节大端头 + 负载）。 */
    public static byte[] encodePacket(int protover, int operation, byte[] body) {
        byte[] payload = body == null ? new byte[0] : body;
        int totalLength = HEADER_LENGTH + payload.length;
        ByteBuffer buffer = ByteBuffer.allocate(totalLength);
        buffer.putInt(totalLength);
        buffer.putShort((short) HEADER_LENGTH);
        buffer.putShort((short) protover);
        buffer.putInt(operation);
        buffer.putInt(1);
        buffer.put(payload);
        return buffer.array();
    }

    /** 解码原始 B 站二进制帧（支持多帧拼接、zlib 压缩帧与 Brotli 压缩帧），返回解析出的弹幕事件列表。 */
    public List<DanmakuMessage> decodePacket(byte[] raw) {
        List<DanmakuMessage> messages = new ArrayList<>();
        if (raw == null || raw.length < HEADER_LENGTH) {
            return messages;
        }
        int offset = 0;
        while (offset + HEADER_LENGTH <= raw.length) {
            ByteBuffer header = ByteBuffer.wrap(raw, offset, HEADER_LENGTH);
            int packetLength = header.getInt();
            int headerLength = Short.toUnsignedInt(header.getShort());
            int protover = Short.toUnsignedInt(header.getShort());
            int operation = header.getInt();

            if (packetLength < headerLength || headerLength < HEADER_LENGTH || offset + packetLength > raw.length) {
                break;
            }
            int bodyOffset = offset + headerLength;
            int bodyLength = packetLength - headerLength;

            if (operation == OP_MESSAGE && bodyLength > 0) {
                if (protover == PROTO_PLAIN_JSON) {
                    String json = new String(raw, bodyOffset, bodyLength, StandardCharsets.UTF_8);
                    parseCommandJson(json).ifPresent(messages::add);
                } else if (protover == PROTO_ZLIB) {
                    byte[] inflated = inflateZlib(raw, bodyOffset, bodyLength);
                    if (inflated.length >= HEADER_LENGTH) {
                        messages.addAll(decodePacket(inflated));
                    }
                } else if (protover == PROTO_BROTLI) {
                    byte[] inflated = inflateBrotli(raw, bodyOffset, bodyLength);
                    if (inflated.length >= HEADER_LENGTH) {
                        messages.addAll(decodePacket(inflated));
                    }
                }
            }
            offset += packetLength;
        }
        return messages;
    }

    /** 解析 {@code op=8} 认证回执中的状态码（返回 {@code Optional.empty()} 表示非 op=8 帧）。 */
    Optional<Integer> extractAuthReplyCode(byte[] raw) {
        if (raw == null || raw.length < HEADER_LENGTH) {
            return Optional.empty();
        }
        int offset = 0;
        while (offset + HEADER_LENGTH <= raw.length) {
            ByteBuffer header = ByteBuffer.wrap(raw, offset, HEADER_LENGTH);
            int packetLength = header.getInt();
            int headerLength = Short.toUnsignedInt(header.getShort());
            header.getShort(); // protover
            int operation = header.getInt();

            if (packetLength < headerLength || headerLength < HEADER_LENGTH || offset + packetLength > raw.length) {
                break;
            }
            if (operation == OP_AUTH_REPLY) {
                int bodyOffset = offset + headerLength;
                int bodyLength = packetLength - headerLength;
                if (bodyLength <= 0) {
                    return Optional.of(0);
                }
                try {
                    String json = new String(raw, bodyOffset, bodyLength, StandardCharsets.UTF_8);
                    JsonNode root = objectMapper.readTree(json);
                    return Optional.of(root.path("code").asInt(0));
                } catch (Exception exception) {
                    return Optional.of(0);
                }
            }
            offset += packetLength;
        }
        return Optional.empty();
    }

    /** 将 B 站单条 JSON 指令（DANMU_MSG / SEND_GIFT / SUPER_CHAT_MESSAGE / GUARD_BUY）映射为统一模型。 */
    public Optional<DanmakuMessage> parseCommandJson(String json) {
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            String cmd = root.path("cmd").asText("");
            if (cmd.startsWith("DANMU_MSG")) {
                return parseDanmuMsg(root.path("info"));
            }
            if ("SEND_GIFT".equals(cmd)) {
                return parseSendGift(root.path("data"));
            }
            if ("SUPER_CHAT_MESSAGE".equals(cmd) || "SUPER_CHAT_MESSAGE_JPN".equals(cmd)) {
                return parseSuperChat(root.path("data"));
            }
            if ("GUARD_BUY".equals(cmd)) {
                return parseGuardBuy(root.path("data"));
            }
            return Optional.empty();
        } catch (Exception exception) {
            log.debug("[BilibiliDanmaku] Failed to parse command JSON: {}", exception.getMessage());
            return Optional.empty();
        }
    }

    private Optional<DanmakuMessage> parseDanmuMsg(JsonNode info) {
        if (!info.isArray() || info.size() < 3) {
            return Optional.empty();
        }
        String content = info.path(1).asText("");
        JsonNode userNode = info.path(2);
        String userId = userNode.path(0).asText("");
        String username = userNode.path(1).asText("");

        JsonNode medalNode = info.path(3);
        int badgeLevel = medalNode.isArray() && medalNode.size() >= 1 ? medalNode.path(0).asInt(0) : 0;
        String badgeName = medalNode.isArray() && medalNode.size() >= 2 ? medalNode.path(1).asText("") : "";

        String userAvatar = "";
        JsonNode extraMeta = info.path(0).path(15).path("user").path("base").path("face");
        if (!extraMeta.isMissingNode() && !extraMeta.isNull()) {
            userAvatar = extraMeta.asText("");
        }

        if (content.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new DanmakuMessage(userId, username, userAvatar, content, badgeName, badgeLevel, false));
    }

    private Optional<DanmakuMessage> parseSendGift(JsonNode data) {
        if (!data.isObject()) {
            return Optional.empty();
        }
        String userId = data.path("uid").asText("");
        String username = data.path("uname").asText("");
        String userAvatar = data.path("face").asText("");
        String action = data.path("action").asText("投喂");
        String giftName = data.path("giftName").asText("礼物");
        int num = Math.max(1, data.path("num").asInt(1));
        JsonNode medal = data.path("medal_info");
        String badgeName = medal.path("medal_name").asText("");
        int badgeLevel = medal.path("medal_level").asInt(0);

        String content = action + " " + giftName + " x" + num;
        return Optional.of(new DanmakuMessage(userId, username, userAvatar, content, badgeName, badgeLevel, true));
    }

    private Optional<DanmakuMessage> parseSuperChat(JsonNode data) {
        if (!data.isObject()) {
            return Optional.empty();
        }
        String userId = data.path("uid").asText("");
        JsonNode userInfo = data.path("user_info");
        String username = userInfo.path("uname").asText("");
        String userAvatar = userInfo.path("face").asText("");
        String message = data.path("message").asText("");
        int price = data.path("price").asInt(0);
        JsonNode medal = data.path("medal_info");
        String badgeName = medal.path("medal_name").asText("");
        int badgeLevel = medal.path("medal_level").asInt(0);

        String content = price > 0 ? "[SC ¥" + price + "] " + message : "[SC] " + message;
        return Optional.of(new DanmakuMessage(userId, username, userAvatar, content, badgeName, badgeLevel, true));
    }

    private Optional<DanmakuMessage> parseGuardBuy(JsonNode data) {
        if (!data.isObject()) {
            return Optional.empty();
        }
        String userId = data.path("uid").asText("");
        String username = data.path("username").asText("");
        String giftName = data.path("gift_name").asText("舰长");
        int num = Math.max(1, data.path("num").asInt(1));
        String content = "开通 " + giftName + " x" + num;
        return Optional.of(new DanmakuMessage(userId, username, "", content, giftName, 0, true));
    }

    private static byte[] inflateZlib(byte[] input, int offset, int length) {
        Inflater inflater = new Inflater();
        ByteArrayOutputStream output = new ByteArrayOutputStream(length * 2);
        byte[] buffer = new byte[4096];
        try {
            inflater.setInput(input, offset, length);
            while (!inflater.finished()) {
                int count = inflater.inflate(buffer);
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        break;
                    }
                } else {
                    output.write(buffer, 0, count);
                }
            }
            return output.toByteArray();
        } catch (DataFormatException exception) {
            log.debug("[BilibiliDanmaku] Zlib inflate failed: {}", exception.getMessage());
            return new byte[0];
        } finally {
            inflater.end();
        }
    }

    private static byte[] inflateBrotli(byte[] input, int offset, int length) {
        try (BrotliInputStream brotli = new BrotliInputStream(new ByteArrayInputStream(input, offset, length));
             ByteArrayOutputStream output = new ByteArrayOutputStream(length * 2)) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = brotli.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        } catch (IOException exception) {
            log.debug("[BilibiliDanmaku] Brotli inflate failed: {}", exception.getMessage());
            return new byte[0];
        }
    }

    private final class BilibiliWsListener implements WebSocket.Listener {
        private final long generation;
        private final String targetRoomId;
        private final DanmakuListener callback;
        private final ByteArrayOutputStream binaryAccumulator = new ByteArrayOutputStream();
        private final AtomicBoolean authConfirmed = new AtomicBoolean(false);

        private BilibiliWsListener(long generation, String targetRoomId, DanmakuListener callback) {
            this.generation = generation;
            this.targetRoomId = targetRoomId;
            this.callback = callback;
        }

        boolean isAuthConfirmed() {
            return authConfirmed.get();
        }

        @Override
        public void onOpen(WebSocket ws) {
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            byte[] chunk = new byte[data.remaining()];
            data.get(chunk);
            binaryAccumulator.write(chunk, 0, chunk.length);
            if (last) {
                byte[] fullFrame = binaryAccumulator.toByteArray();
                binaryAccumulator.reset();
                if (generation == sessionGeneration.get()) {
                    handleFullFrame(ws, fullFrame);
                }
            }
            ws.request(1);
            return CompletableFuture.completedFuture(null);
        }

        private void handleFullFrame(WebSocket ws, byte[] fullFrame) {
            Optional<Integer> authCode = extractAuthReplyCode(fullFrame);
            if (authCode.isPresent()) {
                cancelAuthTimeout();
                int code = authCode.get();
                if (code == 0) {
                    if (authConfirmed.compareAndSet(false, true)) {
                        connected = true;
                        startHeartbeat(generation, ws);
                        log.info("[BilibiliDanmaku] Auth confirmed (op=8 code=0) for real room {}", targetRoomId);
                        if (callback != null) {
                            callback.onConnected(platform(), targetRoomId);
                        }
                    }
                } else {
                    String reason = "B站弹幕认证被拒绝 (op=8 code=" + code + ")，请检查浏览器 Cookie（含 buvid3 / SESSDATA）后重试";
                    log.warn("[BilibiliDanmaku] {}", reason);
                    connected = false;
                    cancelHeartbeat();
                    try {
                        ws.abort();
                    } catch (Exception ignored) {
                    }
                    if (callback != null) {
                        callback.onError(platform(), targetRoomId, new BilibiliHandshakeException(reason, false));
                        callback.onDisconnected(platform(), targetRoomId, reason, false);
                    }
                }
                return;
            }

            if (callback != null) {
                for (DanmakuMessage message : decodePacket(fullFrame)) {
                    callback.onMessage(message);
                }
            }
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            if (generation == sessionGeneration.get()) {
                connected = false;
                cancelHeartbeat();
                cancelAuthTimeout();
                boolean wasAuthed = authConfirmed.get();
                String detail = wasAuthed
                        ? "B站弹幕连接已关闭 (code=" + statusCode + (reason == null || reason.isBlank() ? "" : ", " + reason) + ")"
                        : "B站弹幕认证未通过即被服务端断开 (code=" + statusCode + ")，请检查房间号或配置浏览器 Cookie（含 buvid3 / SESSDATA）";
                if (callback != null) {
                    callback.onDisconnected(platform(), targetRoomId, detail, wasAuthed);
                }
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            if (generation == sessionGeneration.get()) {
                connected = false;
                cancelHeartbeat();
                cancelAuthTimeout();
                String message = "B站弹幕 WebSocket 异常: " + (error == null ? "未知错误" : error.getMessage());
                if (callback != null) {
                    callback.onError(platform(), targetRoomId, error);
                    callback.onDisconnected(platform(), targetRoomId, message, true);
                }
            }
        }
    }

    @PreDestroy
    public void destroy() {
        disconnectInternal(false);
        connectExecutor.shutdownNow();
        heartbeatScheduler.shutdownNow();
    }
}
