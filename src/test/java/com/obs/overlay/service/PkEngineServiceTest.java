package com.obs.overlay.service;

import com.obs.overlay.websocket.MessageBroadcaster;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PkEngineServiceTest {

    private MessageBroadcaster broadcaster;
    private PkEngineService pkEngine;

    @BeforeEach
    void setUp() {
        broadcaster = mock(MessageBroadcaster.class);
        pkEngine = new PkEngineService(broadcaster);
    }

    @Test
    @DisplayName("测试关键词设置与读取")
    void testKeywordSettings() {
        pkEngine.setKeywordA("原神");
        pkEngine.setKeywordB("崩坏");

        assertEquals("原神", pkEngine.getKeywordA());
        assertEquals("崩坏", pkEngine.getKeywordB());

        pkEngine.setKeywords("英雄联盟", "DOTA2");
        assertEquals("英雄联盟", pkEngine.getKeywordA());
        assertEquals("DOTA2", pkEngine.getKeywordB());
    }

    @Test
    @DisplayName("测试5种状态计算逻辑")
    void testComputeStateLogic() {
        // thresholdHigh = 20, thresholdLow = 3
        pkEngine.configure("A", "B", 30, 20, 3);

        // State 3: 平局/势均力敌
        assertEquals(3, pkEngine.computeState(0, 0));
        assertEquals(3, pkEngine.computeState(10, 10));
        assertEquals(3, pkEngine.computeState(10, 8));   // diff = 2 <= 3
        assertEquals(3, pkEngine.computeState(8, 10));   // diff = -2, |-2| <= 3
        assertEquals(3, pkEngine.computeState(10, 7));   // diff = 3 <= 3
        assertEquals(3, pkEngine.computeState(7, 10));   // diff = -3, |-3| <= 3

        // State 2: A 微弱领先 (diff > 3 且 diff < 20)
        assertEquals(2, pkEngine.computeState(14, 10));  // diff = 4
        assertEquals(2, pkEngine.computeState(29, 10));  // diff = 19

        // State 1: A 绝对优势 (diff >= 20)
        assertEquals(1, pkEngine.computeState(30, 10));  // diff = 20
        assertEquals(1, pkEngine.computeState(50, 10));  // diff = 40

        // State 4: B 微弱领先 (-diff > 3 且 -diff < 20)
        assertEquals(4, pkEngine.computeState(10, 14));  // diff = -4
        assertEquals(4, pkEngine.computeState(10, 29));  // diff = -19

        // State 5: B 绝对优势 (-diff >= 20)
        assertEquals(5, pkEngine.computeState(10, 30));  // diff = -20
        assertEquals(5, pkEngine.computeState(10, 50));  // diff = -40
    }

    @Test
    @DisplayName("测试弹幕接收与关键词计数统计")
    void testDanmakuCounting() {
        pkEngine.configure("原神", "星铁", 30, 10, 2);

        pkEngine.onDanmaku("原神启动！");
        pkEngine.onDanmaku("星铁也好玩");
        pkEngine.onDanmaku("无关弹幕666");
        pkEngine.onDanmaku("原神原神！"); // 包含2次原神

        int[] counts = pkEngine.currentCounts();
        assertEquals(3, counts[0], "原神应该命中 3 次");
        assertEquals(1, counts[1], "星铁应该命中 1 次");
    }

    @Test
    @DisplayName("测试状态改变时自动调用 MessageBroadcaster 发送 PK_STATE_CHANGE")
    void testStateChangeBroadcast() {
        pkEngine.configure("A", "B", 30, 5, 1);
        // 初始状态为 3，且刚清空没有任何弹幕

        // 发送弹幕使得 A 领先到 State 2 (diff = 2 > 1 且 < 5)
        pkEngine.onDanmaku("A");
        pkEngine.onDanmaku("A");

        assertEquals(2, pkEngine.getCurrentState());

        ArgumentCaptor<String> eventCaptor = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> dataCaptor = ArgumentCaptor.forClass(Map.class);

        verify(broadcaster, atLeastOnce()).broadcast(eventCaptor.capture(), dataCaptor.capture());

        assertEquals("PK_STATE_CHANGE", eventCaptor.getValue());
        Map<String, Object> data = dataCaptor.getValue();
        assertEquals("A", data.get("keywordA"));
        assertEquals("B", data.get("keywordB"));
        assertEquals(2, data.get("countA"));
        assertEquals(0, data.get("countB"));
        assertEquals(2, data.get("currentState"));
        assertEquals(3, data.get("prevState"));
        assertEquals("A_LEADING", data.get("reason"));

        // 继续发送弹幕使 A 大胜到达 State 1 (diff = 5 >= 5)
        reset(broadcaster);
        pkEngine.onDanmaku("A");
        pkEngine.onDanmaku("A");
        pkEngine.onDanmaku("A");

        assertEquals(1, pkEngine.getCurrentState());
        verify(broadcaster, atLeastOnce()).broadcast(eventCaptor.capture(), dataCaptor.capture());
        assertEquals("PK_STATE_CHANGE", eventCaptor.getValue());
        Map<String, Object> dataState1 = dataCaptor.getValue();
        assertEquals(1, dataState1.get("currentState"));
        assertEquals(2, dataState1.get("prevState"));
        assertEquals("A_DOMINANT", dataState1.get("reason"));

        // 再次发送同类弹幕，状态保持 State 1；PRD 要求计数变化也推送完整快照。
        reset(broadcaster);
        pkEngine.onDanmaku("A");
        verify(broadcaster).broadcast(eventCaptor.capture(), dataCaptor.capture());
        assertEquals("PK_STATE_CHANGE", eventCaptor.getValue());
        Map<String, Object> unchangedStateData = dataCaptor.getValue();
        assertEquals(1, unchangedStateData.get("currentState"));
        assertEquals(1, unchangedStateData.get("prevState"));
        assertEquals(6, unchangedStateData.get("countA"));
    }

    @Test
    @DisplayName("测试 B 侧大胜状态转换与广播")
    void testStateChangeToState5() {
        pkEngine.configure("A", "B", 30, 4, 1);

        // 发送 4 个 B，直接由 State 3 变为 State 5 (B 大胜)
        pkEngine.onDanmaku("B B B B");

        assertEquals(5, pkEngine.getCurrentState());

        ArgumentCaptor<String> eventCaptor = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> dataCaptor = ArgumentCaptor.forClass(Map.class);

        verify(broadcaster, atLeastOnce()).broadcast(eventCaptor.capture(), dataCaptor.capture());
        assertEquals("PK_STATE_CHANGE", eventCaptor.getValue());
        Map<String, Object> data = dataCaptor.getValue();
        assertEquals(5, data.get("currentState"));
        assertEquals(3, data.get("prevState"));
        assertEquals("B_DOMINANT", data.get("reason"));
    }

    @Test
    @DisplayName("测试全场累计模式（windowSeconds <= 0）")
    void testCumulativeMode() throws InterruptedException {
        // windowSeconds = 0 表示不滑动过期
        pkEngine.configure("A", "B", 0, 10, 2);

        pkEngine.onDanmaku("A");
        pkEngine.onDanmaku("B");

        int[] counts = pkEngine.currentCounts();
        assertEquals(1, counts[0]);
        assertEquals(1, counts[1]);
    }

    @Test
    @DisplayName("带发送者信息的投票弹幕会在 PK_STATE_CHANGE 中附带 lastVoter 供前端播报")
    void testVoteEventIncludesLastVoterMetadata() {
        pkEngine.configure("原神", "崩坏", 30, 10, 2);
        reset(broadcaster);

        pkEngine.onDanmaku("原神冲冲冲！", "主播小迷弟", "10086", "高能", 20);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(broadcaster).broadcast(eq("PK_STATE_CHANGE"), dataCaptor.capture());

        Map<String, Object> data = dataCaptor.getValue();
        assertTrue(data.containsKey("lastVoter"));
        @SuppressWarnings("unchecked")
        Map<String, Object> voter = (Map<String, Object>) data.get("lastVoter");
        assertEquals("主播小迷弟", voter.get("username"));
        assertEquals("10086", voter.get("userId"));
        assertEquals("高能", voter.get("badgeName"));
        assertEquals(20, voter.get("badgeLevel"));
        assertEquals("A", voter.get("side"));
        assertEquals("原神", voter.get("keyword"));
        assertEquals(1, voter.get("hits"));
        assertEquals("原神冲冲冲！", voter.get("content"));
    }
}
