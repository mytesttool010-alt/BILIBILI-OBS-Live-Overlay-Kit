package com.obs.overlay.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.obs.overlay.service.danmaku.BilibiliDanmakuClient;
import com.obs.overlay.service.danmaku.DanmakuClient;
import com.obs.overlay.service.danmaku.DanmakuListener;
import com.obs.overlay.service.danmaku.DanmakuMessage;
import com.obs.overlay.service.danmaku.DouyuDanmakuClient;
import com.obs.overlay.service.danmaku.MockDanmakuClient;
import com.obs.overlay.websocket.MessageBroadcaster;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class DanmakuFetcherServiceTest {

    private MessageBroadcaster broadcaster;
    private PkEngineService pkEngineService;
    private TimerService timerService;
    private MutableClock clock;
    private FakeDanmakuClient fakeClient;
    private DanmakuFetcherService service;

    @BeforeEach
    void setUp() {
        broadcaster = mock(MessageBroadcaster.class);
        pkEngineService = mock(PkEngineService.class);
        timerService = mock(TimerService.class);
        clock = new MutableClock(1_700_000_000_000L);
        fakeClient = new FakeDanmakuClient();
        service = new DanmakuFetcherService(
                broadcaster,
                pkEngineService,
                timerService,
                null,
                List.of(new MockDanmakuClient(), fakeClient),
                clock
        );
    }

    @AfterEach
    void tearDown() {
        service.destroy();
    }

    @Test
    @DisplayName("广播 DANMAKU_MESSAGE 时 data 严格包含 PRD §3.2 定义的 7 个字段")
    void broadcastPayloadMatchesPrdSchemaStrictly() {
        DanmakuMessage message = new DanmakuMessage(
                "10086",
                "主播小迷弟",
                "http://example.com/avatar.png",
                "666 这一波太强了",
                "高能",
                20,
                false
        );

        assertTrue(service.sendMockDanmaku(message));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(broadcaster).broadcast(eq("DANMAKU_MESSAGE"), captor.capture());

        Map<String, Object> data = captor.getValue();
        assertEquals(
                Set.of("userId", "username", "userAvatar", "content", "badgeName", "badgeLevel", "isGift"),
                data.keySet()
        );
        assertEquals("10086", data.get("userId"));
        assertEquals("主播小迷弟", data.get("username"));
        assertEquals("http://example.com/avatar.png", data.get("userAvatar"));
        assertEquals("666 这一波太强了", data.get("content"));
        assertEquals("高能", data.get("badgeName"));
        assertEquals(20, data.get("badgeLevel"));
        assertEquals(false, data.get("isGift"));
    }

    @Test
    @DisplayName("屏蔽词支持动态增删且忽略大小写拦截")
    void blockedWordsCanBeAddedAndRemovedDynamically() {
        service.addBlockedWord("SpamAd");

        assertFalse(service.sendMockDanmaku("u1", "路人", "", "点击领取 spamad 福利", "", 5, false));
        verify(broadcaster, never()).broadcast(anyString(), any());
        verify(pkEngineService, never()).onDanmaku(anyString(), anyString(), anyString(), anyString(), anyInt());

        assertTrue(service.removeBlockedWord("spamad"));
        assertTrue(service.sendMockDanmaku("u1", "路人", "", "点击领取 spamad 福利", "", 5, false));
        verify(broadcaster, times(1)).broadcast(eq("DANMAKU_MESSAGE"), any());
    }

    @Test
    @DisplayName("同一用户高频刷屏会被节流，窗口过期后自动恢复，且不影响其他用户与礼物")
    void sameUserSpamIsThrottledAndRecoversAfterWindow() {
        service.setFilterSpam(true);
        service.setSpamThrottle(5_000L, 2);

        // 同一用户 u1 在 5 秒内最多允许 2 条普通弹幕
        assertTrue(service.sendMockDanmaku("u1", "刷屏侠", "", "666", "铁粉", 10, false));
        clock.advanceMillis(500);
        assertTrue(service.sendMockDanmaku("u1", "刷屏侠", "", "666", "铁粉", 10, false));
        clock.advanceMillis(500);
        assertFalse(service.sendMockDanmaku("u1", "刷屏侠", "", "666", "铁粉", 10, false));

        // 其他用户 u2 不受影响
        assertTrue(service.sendMockDanmaku("u2", "正常观众", "", "666", "铁粉", 10, false));

        // 同一用户发送礼物连击不受普通弹幕刷屏节流限制
        assertTrue(service.sendMockDanmaku("u1", "刷屏侠", "", "投喂 火箭 x1", "铁粉", 10, true));

        // 超过滑动窗口后 u1 恢复发言
        clock.advanceMillis(5_001L);
        assertTrue(service.sendMockDanmaku("u1", "刷屏侠", "", "恢复发言", "铁粉", 10, false));

        verify(broadcaster, times(5)).broadcast(eq("DANMAKU_MESSAGE"), any());
    }

    @Test
    @DisplayName("按粉丝勋章等级 badgeLevel 开关与阈值过滤")
    void badgeLevelFilterSwitchAndThresholdWork() {
        service.setMinimumBadgeFilter(false, 10);
        assertTrue(service.sendMockDanmaku("u1", "新人", "", "你好", "", 0, false));

        service.setMinimumBadgeFilter(true, 10);
        assertFalse(service.sendMockDanmaku("u2", "低级粉", "", "看不到我", "星尘", 9, false));
        assertTrue(service.sendMockDanmaku("u3", "老粉", "", "刚好达标", "星尘", 10, false));
        assertTrue(service.sendMockDanmaku("u4", "大佬", "", "高能发言", "高能", 25, false));

        verify(broadcaster, times(3)).broadcast(eq("DANMAKU_MESSAGE"), any());
    }

    @Test
    @DisplayName("跨模块联动：普通弹幕转发 PK 引擎，礼物与关键词规则触发 TimerService.adjustSeconds")
    void crossModuleLinkageForwardsToPkAndAdjustsTimer() {
        service.configureLinkage(true, true, 30, Map.of("加时", 60, "减时", -15));
        service.addBlockedWord("违禁词");

        // 1. 普通弹幕：广播 + 转发 PK（附带用户名与勋章） + 触发关键词加时
        assertTrue(service.sendMockDanmaku("u1", "观众A", "", "支持原神 加时！", "铁粉", 12, false));
        verify(pkEngineService).onDanmaku("支持原神 加时！", "观众A", "u1", "铁粉", 12);
        verify(timerService).adjustSeconds(60);

        // 2. 礼物事件：广播 + 触发礼物加时，不转发普通 PK 文本统计
        assertTrue(service.sendMockDanmaku("u2", "大佬B", "", "投喂 嘉年华 x1", "舰长", 30, true));
        verify(pkEngineService, times(1)).onDanmaku(anyString(), anyString(), anyString(), anyString(), anyInt());
        verify(timerService).adjustSeconds(30);

        // 3. 关键词减时
        assertTrue(service.sendMockDanmaku("u3", "观众C", "", "快点减时吧", "铁粉", 5, false));
        verify(timerService).adjustSeconds(-15);

        // 4. 被屏蔽词拦截的弹幕不会触发 PK 统计或计时器调整
        assertFalse(service.sendMockDanmaku("u4", "观众D", "", "违禁词 加时", "铁粉", 15, false));
        verify(pkEngineService, times(2)).onDanmaku(anyString(), anyString(), anyString(), anyString(), anyInt());
        verify(timerService, times(3)).adjustSeconds(anyInt());
    }

    @Test
    @DisplayName("支持动态更换房间号重连以及非主动断线后的自动重连")
    void dynamicRoomSwitchingAndAutoReconnect() throws InterruptedException {
        service.setReconnectBackoff(30, 120);

        service.connect("fake", "10001");
        assertTrue(service.isConnected());
        assertEquals("fake", service.getPlatform());
        assertEquals("10001", service.getRoomId());

        // 动态更换房间号：应断开旧房并连上新房
        service.switchRoom("20002");
        assertTrue(service.isConnected());
        assertEquals("20002", service.getRoomId());
        assertEquals(List.of("10001", "20002"), fakeClient.connectedRooms);
        assertTrue(fakeClient.disconnectCount.get() >= 1);

        // 模拟网络异常断线，验证自动重连触发并重新连上 20002
        CountDownLatch reconnectedLatch = new CountDownLatch(1);
        fakeClient.onNextConnect = reconnectedLatch::countDown;
        fakeClient.simulateUnexpectedDrop("TCP reset");

        assertTrue(reconnectedLatch.await(2, TimeUnit.SECONDS), "应自动触发断线重连");
        assertTrue(service.isConnected());
        assertEquals("20002", service.getRoomId());
        assertEquals(List.of("10001", "20002", "20002"), fakeClient.connectedRooms);

        // 主动断开后不再重连
        service.disconnect();
        assertFalse(service.isConnected());
    }

    @Test
    @DisplayName("B 站二进制帧解码支持明文 JSON 与 zlib 压缩帧（DANMU_MSG / SEND_GIFT）")
    void bilibiliProtocolDecodingHandlesPlainAndZlibFrames() {
        BilibiliDanmakuClient client = new BilibiliDanmakuClient(new ObjectMapper());
        String danmuJson = """
                {
                  "cmd": "DANMU_MSG",
                  "info": [
                    [],
                    "B站弹幕测试666",
                    [123456, "哔哩观众"],
                    [18, "高能粉"]
                  ]
                }
                """;
        String giftJson = """
                {
                  "cmd": "SEND_GIFT",
                  "data": {
                    "uid": 999,
                    "uname": "舰长大人",
                    "face": "http://i0.hdslb.com/face.jpg",
                    "action": "投喂",
                    "giftName": "小电视飞船",
                    "num": 2,
                    "medal_info": {
                      "medal_name": "高能粉",
                      "medal_level": 25
                    }
                  }
                }
                """;

        byte[] inner1 = BilibiliDanmakuClient.encodePacket(
                BilibiliDanmakuClient.PROTO_PLAIN_JSON,
                BilibiliDanmakuClient.OP_MESSAGE,
                danmuJson.getBytes(StandardCharsets.UTF_8)
        );
        byte[] inner2 = BilibiliDanmakuClient.encodePacket(
                BilibiliDanmakuClient.PROTO_PLAIN_JSON,
                BilibiliDanmakuClient.OP_MESSAGE,
                giftJson.getBytes(StandardCharsets.UTF_8)
        );

        byte[] combined = new byte[inner1.length + inner2.length];
        System.arraycopy(inner1, 0, combined, 0, inner1.length);
        System.arraycopy(inner2, 0, combined, inner1.length, inner2.length);

        byte[] compressed = deflateZlib(combined);
        byte[] outerZlibPacket = BilibiliDanmakuClient.encodePacket(
                BilibiliDanmakuClient.PROTO_ZLIB,
                BilibiliDanmakuClient.OP_MESSAGE,
                compressed
        );

        List<DanmakuMessage> decoded = client.decodePacket(outerZlibPacket);
        assertEquals(2, decoded.size());

        DanmakuMessage first = decoded.get(0);
        assertEquals("123456", first.userId());
        assertEquals("哔哩观众", first.username());
        assertEquals("B站弹幕测试666", first.content());
        assertEquals("高能粉", first.badgeName());
        assertEquals(18, first.badgeLevel());
        assertFalse(first.isGift());

        DanmakuMessage second = decoded.get(1);
        assertEquals("999", second.userId());
        assertEquals("舰长大人", second.username());
        assertEquals("http://i0.hdslb.com/face.jpg", second.userAvatar());
        assertEquals("投喂 小电视飞船 x2", second.content());
        assertEquals("高能粉", second.badgeName());
        assertEquals(25, second.badgeLevel());
        assertTrue(second.isGift());
        client.destroy();
    }

    @Test
    @DisplayName("斗鱼 STT 协议解析支持 chatmsg / dgb 与 @S @A 反转义")
    void douyuSttProtocolParsingWorks() {
        Optional<DanmakuMessage> chat = DouyuDanmakuClient.parseSttMessage(
                "type@=chatmsg/uid@=8888/nn@=斗鱼水友/txt@=A@SB @A主播666/bnn@=鱼丸/bl@=14/ic@=avatar_v3@S2024/"
        );
        assertTrue(chat.isPresent());
        assertEquals("8888", chat.get().userId());
        assertEquals("斗鱼水友", chat.get().username());
        assertEquals("A/B @主播666", chat.get().content());
        assertEquals("鱼丸", chat.get().badgeName());
        assertEquals(14, chat.get().badgeLevel());
        assertFalse(chat.get().isGift());

        Optional<DanmakuMessage> gift = DouyuDanmakuClient.parseSttMessage(
                "type@=dgb/uid@=7777/nn@=土豪/gfid@=20000/gfcnt@=3/bnn@=超火/bl@=22/"
        );
        assertTrue(gift.isPresent());
        assertTrue(gift.get().isGift());
        assertEquals("送出礼物#20000 x3", gift.get().content());
        assertEquals(22, gift.get().badgeLevel());

        byte[] encoded = DouyuDanmakuClient.encodePacket("type@=mrkl/");
        assertTrue(encoded.length > 12);
        assertEquals(0, encoded[encoded.length - 1]);
    }

    private static byte[] deflateZlib(byte[] input) {
        Deflater deflater = new Deflater();
        deflater.setInput(input);
        deflater.finish();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        while (!deflater.finished()) {
            int count = deflater.deflate(buffer);
            output.write(buffer, 0, count);
        }
        deflater.end();
        return output.toByteArray();
    }

    private static final class MutableClock extends Clock {
        private long millis;

        private MutableClock(long initialMillis) {
            this.millis = initialMillis;
        }

        void advanceMillis(long delta) {
            this.millis += delta;
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }
    }

    private static final class FakeDanmakuClient implements DanmakuClient {
        final List<String> connectedRooms = new ArrayList<>();
        final AtomicInteger disconnectCount = new AtomicInteger(0);
        volatile Runnable onNextConnect;
        private volatile boolean connected;
        private volatile String roomId = "";
        private volatile DanmakuListener listener;

        @Override
        public String platform() {
            return "fake";
        }

        @Override
        public synchronized void connect(String roomId, DanmakuListener listener) {
            this.roomId = roomId;
            this.listener = listener;
            this.connected = true;
            this.connectedRooms.add(roomId);
            if (listener != null) {
                listener.onConnected(platform(), roomId);
            }
            Runnable hook = this.onNextConnect;
            this.onNextConnect = null;
            if (hook != null) {
                hook.run();
            }
        }

        @Override
        public synchronized void disconnect() {
            disconnectCount.incrementAndGet();
            this.connected = false;
            this.listener = null;
        }

        @Override
        public boolean isConnected() {
            return connected;
        }

        @Override
        public String currentRoomId() {
            return roomId;
        }

        void simulateUnexpectedDrop(String reason) {
            DanmakuListener current = this.listener;
            String currentRoom = this.roomId;
            this.connected = false;
            if (current != null) {
                current.onDisconnected(platform(), currentRoom, reason, true);
            }
        }
    }
}
