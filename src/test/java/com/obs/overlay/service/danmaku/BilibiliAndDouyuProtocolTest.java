package com.obs.overlay.service.danmaku;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.obs.overlay.service.DanmakuFetcherService;
import com.obs.overlay.service.PkEngineService;
import com.obs.overlay.service.TimerService;
import com.obs.overlay.service.danmaku.BilibiliDanmakuClient.BilibiliHandshakeException;
import com.obs.overlay.service.danmaku.BilibiliDanmakuClient.HandshakeContext;
import com.obs.overlay.service.danmaku.BilibiliDanmakuClient.HttpGetResult;
import com.obs.overlay.websocket.MessageBroadcaster;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class BilibiliAndDouyuProtocolTest {

    private static final String SAMPLE_IMG_URL =
            "https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png";
    private static final String SAMPLE_SUB_URL =
            "https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png";

    @Test
    @DisplayName("B站 WBI mixin_key 与 w_rid/wts 签名严格符合官方规范")
    void bilibiliWbiSigningMatchesExpectedVector() {
        String mixinKey = BilibiliDanmakuClient.computeWbiMixinKey(SAMPLE_IMG_URL, SAMPLE_SUB_URL);
        assertEquals("ea1db124af3c7062474693fa704f4ff8", mixinKey);

        Map<String, String> params = new LinkedHashMap<>();
        params.put("id", "22637261");
        params.put("type", "0");
        String signed = BilibiliDanmakuClient.signWbiParams(params, mixinKey, 1700000000L);

        assertTrue(signed.startsWith("id=22637261&type=0&wts=1700000000&w_rid="));
        String wRid = signed.substring(signed.indexOf("w_rid=") + 6);
        assertEquals(32, wRid.length());
        assertTrue(wRid.matches("[0-9a-f]{32}"));
    }

    @Test
    @DisplayName("B站握手流程：短号解析、自动获取 buvid3、WBI 签名 getDanmuInfo、动态 host_list 与 op=7 认证包")
    void bilibiliHandshakeResolvesShortRoomBuvidWbiAndHosts() {
        List<String> requestedUrls = new ArrayList<>();
        AtomicReference<String> danmuInfoCookieHeader = new AtomicReference<>("");

        BilibiliDanmakuClient client = new BilibiliDanmakuClient(
                new ObjectMapper(),
                BilibiliDanmakuClient.DEFAULT_ENDPOINT,
                (url, headers) -> {
                    requestedUrls.add(url);
                    if (url.contains("/room/v1/Room/room_init")) {
                        return new HttpGetResult(200, """
                                {"code":0,"data":{"room_id":22637261,"short_id":7777}}
                                """);
                    }
                    if (url.contains("/x/frontend/finger/spi")) {
                        return new HttpGetResult(200, """
                                {"code":0,"data":{"b_3":"AUTO-BUVID3-UUID-INFOC","b_4":"AUTO-BUVID4"}}
                                """);
                    }
                    if (url.contains("/x/web-interface/nav")) {
                        return new HttpGetResult(200, """
                                {
                                  "code": -101,
                                  "data": {
                                    "wbi_img": {
                                      "img_url": "%s",
                                      "sub_url": "%s"
                                    }
                                  }
                                }
                                """.formatted(SAMPLE_IMG_URL, SAMPLE_SUB_URL));
                    }
                    if (url.contains("/xlive/web-room/v1/index/getDanmuInfo")) {
                        danmuInfoCookieHeader.set(headers.getOrDefault("Cookie", ""));
                        assertTrue(headers.containsKey("User-Agent"));
                        assertTrue(headers.get("Referer").contains("live.bilibili.com/22637261"));
                        assertEquals("https://live.bilibili.com", headers.get("Origin"));
                        return new HttpGetResult(200, """
                                {
                                  "code": 0,
                                  "data": {
                                    "token": "REAL_DANMU_TOKEN_XYZ",
                                    "host_list": [
                                      {"host": "tx-sh-live-comet-01.chat.bilibili.com", "wss_port": 443},
                                      {"host": "broadcastlv.chat.bilibili.com", "wss_port": 2245}
                                    ]
                                  }
                                }
                                """);
                    }
                    return new HttpGetResult(404, "{}");
                }
        );

        // 配置仅含 SESSDATA 和 DedeUserID 的 Cookie（缺失 buvid3 时应自动调 finger/spi 补齐）
        client.setCookie("SESSDATA=secret_session_value; DedeUserID=9527001");
        assertTrue(client.hasCookie());

        AtomicReference<String> resolvedCallback = new AtomicReference<>("");
        HandshakeContext ctx = client.prepareHandshake(7777L, new DanmakuListener() {
            @Override
            public void onMessage(DanmakuMessage message) {}

            @Override
            public void onRoomResolved(String platform, String inputRoomId, String realRoomId) {
                resolvedCallback.set(inputRoomId + "->" + realRoomId);
            }
        });

        assertEquals("7777->22637261", resolvedCallback.get());
        assertEquals(22637261L, ctx.realRoomId());
        assertEquals(9527001L, ctx.uid());
        assertEquals("AUTO-BUVID3-UUID-INFOC", ctx.buvid());
        assertEquals("REAL_DANMU_TOKEN_XYZ", ctx.token());
        assertEquals(List.of(
                URI.create("wss://tx-sh-live-comet-01.chat.bilibili.com:443/sub"),
                URI.create("wss://broadcastlv.chat.bilibili.com:2245/sub")
        ), ctx.wssEndpoints());

        // 校验 getDanmuInfo 携带了 WBI w_rid/wts 签名与补齐后的 buvid3 Cookie
        String danmuInfoReq = requestedUrls.stream()
                .filter(u -> u.contains("getDanmuInfo"))
                .findFirst()
                .orElseThrow();
        assertTrue(danmuInfoReq.contains("id=22637261"));
        assertTrue(danmuInfoReq.contains("type=0"));
        assertTrue(danmuInfoReq.contains("wts="));
        assertTrue(danmuInfoReq.contains("w_rid="));
        assertTrue(danmuInfoCookieHeader.get().contains("buvid3=AUTO-BUVID3-UUID-INFOC"));
        assertTrue(danmuInfoCookieHeader.get().contains("SESSDATA=secret_session_value"));

        // 校验 op=7 认证包字段完整
        Map<String, Object> auth = BilibiliDanmakuClient.buildAuthPayload(
                ctx.uid(), ctx.realRoomId(), ctx.buvid(), ctx.token());
        assertEquals(9527001L, auth.get("uid"));
        assertEquals(22637261L, auth.get("roomid"));
        assertEquals(BilibiliDanmakuClient.PROTO_BROTLI, auth.get("protover"));
        assertEquals("AUTO-BUVID3-UUID-INFOC", auth.get("buvid"));
        assertEquals("web", auth.get("platform"));
        assertEquals(2, auth.get("type"));
        assertEquals("REAL_DANMU_TOKEN_XYZ", auth.get("key"));

        client.destroy();
    }

    @Test
    @DisplayName("B站 getDanmuInfo 返回 -352 风控错误时明确报错且不静默无限重连")
    void bilibiliRiskControlErrorIsNonRetryableWithClearMessage() {
        BilibiliDanmakuClient client = new BilibiliDanmakuClient(
                new ObjectMapper(),
                BilibiliDanmakuClient.DEFAULT_ENDPOINT,
                (url, headers) -> {
                    if (url.contains("room_init")) {
                        return new HttpGetResult(200, "{\"code\":0,\"data\":{\"room_id\":100001}}");
                    }
                    if (url.contains("finger/spi")) {
                        return new HttpGetResult(200, "{\"code\":0,\"data\":{\"b_3\":\"SPI_B3\"}}");
                    }
                    if (url.contains("web-interface/nav")) {
                        return new HttpGetResult(200, "{\"code\":0,\"data\":{\"wbi_img\":{\"img_url\":\""
                                + SAMPLE_IMG_URL + "\",\"sub_url\":\"" + SAMPLE_SUB_URL + "\"}}}");
                    }
                    if (url.contains("getDanmuInfo")) {
                        return new HttpGetResult(200, "{\"code\":-352,\"message\":\"风控校验失败\"}");
                    }
                    return new HttpGetResult(404, "{}");
                }
        );

        BilibiliHandshakeException ex = assertThrows(
                BilibiliHandshakeException.class,
                () -> client.prepareHandshake(100001L, null)
        );
        assertFalse(ex.isRetryable(), "风控 -352 不应静默无限重连");
        assertTrue(ex.getMessage().contains("-352"));
        assertTrue(ex.getMessage().contains("Cookie"));
        client.destroy();
    }

    @Test
    @DisplayName("B站支持 protover=3 Brotli 压缩帧解码与 op=8 认证回执码解析")
    void bilibiliDecodesBrotliProtover3AndAuthReply() {
        BilibiliDanmakuClient client = new BilibiliDanmakuClient(new ObjectMapper());

        String danmuJson = """
                {
                  "cmd": "DANMU_MSG",
                  "info": [[], "Brotli 解压成功！", [555, "测试B站用户"], [15, "舰队"]]
                }
                """;
        byte[] innerFrame = BilibiliDanmakuClient.encodePacket(
                BilibiliDanmakuClient.PROTO_PLAIN_JSON,
                BilibiliDanmakuClient.OP_MESSAGE,
                danmuJson.getBytes(StandardCharsets.UTF_8)
        );
        byte[] brotliCompressed = wrapAsRfc7932UncompressedBrotli(innerFrame);
        byte[] outerBrotliPacket = BilibiliDanmakuClient.encodePacket(
                BilibiliDanmakuClient.PROTO_BROTLI,
                BilibiliDanmakuClient.OP_MESSAGE,
                brotliCompressed
        );

        List<DanmakuMessage> messages = client.decodePacket(outerBrotliPacket);
        assertEquals(1, messages.size());
        assertEquals("555", messages.get(0).userId());
        assertEquals("测试B站用户", messages.get(0).username());
        assertEquals("Brotli 解压成功！", messages.get(0).content());
        assertEquals("舰队", messages.get(0).badgeName());
        assertEquals(15, messages.get(0).badgeLevel());

        byte[] authOk = BilibiliDanmakuClient.encodePacket(
                BilibiliDanmakuClient.PROTO_HEARTBEAT_OR_AUTH,
                BilibiliDanmakuClient.OP_AUTH_REPLY,
                "{\"code\":0}".getBytes(StandardCharsets.UTF_8)
        );
        byte[] authRejected = BilibiliDanmakuClient.encodePacket(
                BilibiliDanmakuClient.PROTO_HEARTBEAT_OR_AUTH,
                BilibiliDanmakuClient.OP_AUTH_REPLY,
                "{\"code\":-101}".getBytes(StandardCharsets.UTF_8)
        );
        assertEquals(Optional.of(0), client.extractAuthReplyCode(authOk));
        assertEquals(Optional.of(-101), client.extractAuthReplyCode(authRejected));
        client.destroy();
    }

    @Test
    @DisplayName("斗鱼默认切换为 danmuproxy.douyu.com:8601 并支持备选端口与服务端错误帧识别")
    void douyuUsesStableProxyEndpointWithFallbackPortsAndErrorParsing() {
        DouyuDanmakuClient client = new DouyuDanmakuClient();
        assertEquals("danmuproxy.douyu.com", client.getHost());
        assertEquals(8601, client.getPort());

        List<InetSocketAddress> candidates = client.candidateEndpoints();
        assertEquals(4, candidates.size());
        assertEquals(8601, candidates.get(0).getPort());
        assertEquals(8602, candidates.get(1).getPort());
        assertEquals(12601, candidates.get(2).getPort());
        assertEquals(12602, candidates.get(3).getPort());

        // 自定义 host 仅连接配置的自定义节点
        client.setEndpoint("custom.douyu.local", 9001);
        List<InetSocketAddress> customCandidates = client.candidateEndpoints();
        assertEquals(1, customCandidates.size());
        assertEquals("custom.douyu.local", customCandidates.get(0).getHostString());
        assertEquals(9001, customCandidates.get(0).getPort());

        Optional<String> serverErr = DouyuDanmakuClient.extractServerError("type@=error/code@=51/");
        assertTrue(serverErr.isPresent());
        assertTrue(serverErr.get().contains("51"));
        assertTrue(DouyuDanmakuClient.extractServerError("type@=chatmsg/txt@=hi/").isEmpty());
        client.destroy();
    }

    @Test
    @DisplayName("DanmakuFetcherService 凭证热更新脱敏展示，不回显明文 Cookie")
    void fetcherServiceMasksCookieAndNeverExposesPlaintextInStatus() {
        DanmakuFetcherService service = new DanmakuFetcherService(
                mock(MessageBroadcaster.class),
                mock(PkEngineService.class),
                mock(TimerService.class)
        );
        try {
            assertFalse(service.hasCookie());
            assertEquals("未配置", service.getCookieHint());

            service.setCookie("SESSDATA=super_secret_token_123; buvid3=ABC-DEF; DedeUserID=42");
            Map<String, Object> status = service.status();

            assertEquals(true, status.get("hasCookie"));
            String hint = String.valueOf(status.get("cookieHint"));
            assertTrue(hint.contains("buvid3"));
            assertTrue(hint.contains("SESSDATA"));
            assertFalse(status.toString().contains("super_secret_token_123"), "status 绝不能泄露明文 Cookie");

            service.clearCookie();
            assertFalse(service.hasCookie());
            assertEquals("未配置", service.status().get("cookieHint"));
        } finally {
            service.destroy();
        }
    }

    /** 按 RFC 7932 §9.2 封装合法的无压缩 Brotli 字节流（ISLAST=0, ISUNCOMPRESSED=1 + 终止空块）。 */
    private static byte[] wrapAsRfc7932UncompressedBrotli(byte[] payload) {
        int mlen = payload.length;
        int mlenMinus1 = mlen - 1;
        byte[] out = new byte[3 + mlen + 1];
        out[0] = (byte) ((mlenMinus1 & 0x0F) << 4);
        out[1] = (byte) ((mlenMinus1 >> 4) & 0xFF);
        out[2] = (byte) (0x10 | ((mlenMinus1 >> 12) & 0x0F));
        System.arraycopy(payload, 0, out, 3, mlen);
        out[3 + mlen] = 0x03; // ISLAST=1, ISLASTEMPTY=1
        return out;
    }
}
