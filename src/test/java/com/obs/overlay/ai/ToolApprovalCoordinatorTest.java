package com.obs.overlay.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.obs.overlay.ai.agent.ToolApprovalCoordinator;
import com.obs.overlay.ai.model.AiModels.PendingApprovalPayload;
import com.obs.overlay.ai.model.AiModels.ToolRiskLevel;
import com.obs.overlay.ai.model.AiModels.UserModelConfigInput;
import com.obs.overlay.ai.security.UnauthorizedException;
import com.obs.overlay.ai.tools.ObsControlGateway;
import com.obs.overlay.ai.tools.ObsToolRegistry;
import com.obs.overlay.controller.OverlayController;
import com.obs.overlay.service.DanmakuFetcherService;
import com.obs.overlay.service.NeteaseMusicService;
import com.obs.overlay.service.PkAssetScannerService;
import com.obs.overlay.service.PkEngineService;
import com.obs.overlay.service.TimerService;
import com.obs.overlay.service.music.NeteaseMetadataClient;
import com.obs.overlay.service.music.WindowTitleReader;
import com.obs.overlay.websocket.MessageBroadcaster;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class ToolApprovalCoordinatorTest {

    private TimerService timerService;
    private PkEngineService pkEngineService;
    private DanmakuFetcherService danmakuFetcherService;
    private NeteaseMusicService neteaseMusicService;
    private List<Map<String, Object>> capturedAudits;
    private ToolApprovalCoordinator coordinator;

    private static final UserModelConfigInput DUMMY_MODEL =
            new UserModelConfigInput("openai", "", "gpt-4o-mini", "sk-test");

    @BeforeEach
    void setUp() {
        MessageBroadcaster broadcaster = mock(MessageBroadcaster.class);
        OverlayController overlayController = new OverlayController(broadcaster);
        timerService = new TimerService(broadcaster);
        pkEngineService = new PkEngineService(broadcaster);
        PkAssetScannerService scanner = new PkAssetScannerService();
        danmakuFetcherService = new DanmakuFetcherService(broadcaster, pkEngineService, timerService);
        WindowTitleReader windowReader = Optional::empty;
        NeteaseMetadataClient metadataClient = mock(NeteaseMetadataClient.class);
        neteaseMusicService = new NeteaseMusicService(broadcaster, windowReader, metadataClient, Clock.systemUTC());

        ObsControlGateway gateway = new ObsControlGateway(
                overlayController,
                timerService,
                pkEngineService,
                scanner,
                danmakuFetcherService,
                neteaseMusicService,
                new ObjectMapper(),
                RestClient.builder().build(),
                8080,
                3001
        );

        capturedAudits = new ArrayList<>();
        coordinator = new ToolApprovalCoordinator(
                new ObsToolRegistry(),
                gateway,
                null,
                (token, row) -> capturedAudits.add(row),
                (cfg, sys, usr) -> "AI中文汇报：" + usr.lines().findFirst().orElse("已完成")
        );
    }

    @AfterEach
    void tearDown() {
        timerService.destroy();
        danmakuFetcherService.destroy();
        neteaseMusicService.destroy();
    }

    @Test
    @DisplayName("低风险工具在开启 autoApproveLowRisk 时直接自动执行并写入 auto 审计日志")
    void autoExecutesLowRiskToolAndWritesAutoAuditLog() {
        ToolApprovalCoordinator.DispatchOutcome outcome = coordinator.evaluateAndDispatch(
                new ToolApprovalCoordinator.DispatchRequest(
                        "thread-low-1", "call-1", "user-a", "jwt-a",
                        "http://localhost:8080", true, "设置倒计时 5 分钟",
                        DUMMY_MODEL, "timer_control", Map.of("action", "time", "minutes", 5)
                )
        );

        assertTrue(outcome.executed());
        assertFalse(outcome.awaitingApproval());
        assertNull(outcome.pendingApproval());
        assertEquals(ToolRiskLevel.LOW, outcome.riskLevel());
        assertEquals(300L, timerService.status().get("targetSeconds"));
        assertEquals(0, coordinator.pendingCount());

        assertEquals(1, capturedAudits.size());
        assertEquals("auto", capturedAudits.get(0).get("decision"));
        assertEquals("low", capturedAudits.get(0).get("risk_level"));
        assertEquals("timer_control", capturedAudits.get(0).get("tool_name"));
    }

    @Test
    @DisplayName("关闭 autoApproveLowRisk 时即使是低风险操作也会挂起等待审批")
    void suspendsLowRiskToolWhenAutoApproveIsDisabled() {
        timerService.setTargetSeconds(120);

        ToolApprovalCoordinator.DispatchOutcome outcome = coordinator.evaluateAndDispatch(
                new ToolApprovalCoordinator.DispatchRequest(
                        "thread-manual-1", "call-2", "user-a", "jwt-a",
                        "http://localhost:8080", false, "把计时器设为 10 分钟",
                        DUMMY_MODEL, "timer_control", Map.of("action", "time", "minutes", 10)
                )
        );

        assertFalse(outcome.executed());
        assertTrue(outcome.awaitingApproval());
        assertNotNull(outcome.pendingApproval());
        assertEquals(120L, timerService.status().get("targetSeconds"), "挂起阶段绝不能提前执行工具");
        assertEquals(1, coordinator.pendingCount());
        assertTrue(capturedAudits.isEmpty());
    }

    @Test
    @DisplayName("高风险工具触发挂起不提前执行，批准后执行并写入 approved 审计日志")
    void suspendsHighRiskToolAndExecutesOnApproval() {
        pkEngineService.simulateState(1);
        assertEquals(1, pkEngineService.getCurrentState());

        ToolApprovalCoordinator.DispatchOutcome outcome = coordinator.evaluateAndDispatch(
                new ToolApprovalCoordinator.DispatchRequest(
                        "thread-high-approve", "call-3", "user-a", "jwt-a",
                        "http://localhost:8080", true, "清零当前 PK 比分",
                        DUMMY_MODEL, "pk_reset_or_stop", Map.of("action", "reset")
                )
        );

        assertFalse(outcome.executed());
        assertTrue(outcome.awaitingApproval());
        PendingApprovalPayload payload = outcome.pendingApproval();
        assertNotNull(payload);
        assertEquals("thread-high-approve", payload.threadId());
        assertEquals("pk_reset_or_stop", payload.toolName());
        assertEquals("high", payload.riskLevel());
        assertEquals(1, pkEngineService.getCurrentState(), "高风险操作审批前绝不能执行");

        // 跨用户恶意审批必须被拦截
        assertThrows(UnauthorizedException.class, () ->
                coordinator.resolveApproval("thread-high-approve", "user-other", "jwt-other", true, "", DUMMY_MODEL));
        assertEquals(1, coordinator.pendingCount());

        // 原用户批准执行
        ToolApprovalCoordinator.ApprovalResolutionResult resolved = coordinator.resolveApproval(
                "thread-high-approve", "user-a", "jwt-a", true, "确认清零", DUMMY_MODEL
        );

        assertTrue(resolved.ok());
        assertTrue(resolved.approved());
        assertEquals("executed", resolved.status());
        assertEquals("approved", resolved.decision());
        assertEquals(3, pkEngineService.getCurrentState(), "批准后应已重置为平局 State 3");
        assertNotNull(resolved.agentSummary());
        assertTrue(resolved.agentSummary().contains("AI中文汇报"));
        assertEquals(0, coordinator.pendingCount());

        assertEquals(1, capturedAudits.size());
        assertEquals("approved", capturedAudits.get(0).get("decision"));
        assertEquals("high", capturedAudits.get(0).get("risk_level"));

        // 防止重复点击二次执行
        assertThrows(IllegalArgumentException.class, () ->
                coordinator.resolveApproval("thread-high-approve", "user-a", "jwt-a", true, "", DUMMY_MODEL));
    }

    @Test
    @DisplayName("拒绝高风险操作时安全中止不执行，并写入脱敏后的 rejected 审计日志")
    void abortsHighRiskToolSafelyOnRejectionWithSanitizedAuditArgs() {
        ToolApprovalCoordinator.DispatchOutcome outcome = coordinator.evaluateAndDispatch(
                new ToolApprovalCoordinator.DispatchRequest(
                        "thread-high-reject", "call-4", "user-a", "jwt-a",
                        "http://localhost:8080", true, "切到 B 站房间 22637261",
                        DUMMY_MODEL, "danmaku_connection", Map.of(
                                "action", "connect",
                                "platform", "bilibili",
                                "roomId", "22637261",
                                "cookie", "SESSDATA=top-secret-token-abc"
                        )
                )
        );

        assertTrue(outcome.awaitingApproval());
        assertFalse(outcome.pendingApproval().toolArgs().containsKey("cookie"));
        assertEquals(true, outcome.pendingApproval().toolArgs().get("cookieProvided"));

        ToolApprovalCoordinator.ApprovalResolutionResult rejected = coordinator.resolveApproval(
                "thread-high-reject", "user-a", "jwt-a", false, "点错了不用切房", DUMMY_MODEL
        );

        assertTrue(rejected.ok());
        assertFalse(rejected.approved());
        assertEquals("rejected", rejected.status());
        assertEquals("rejected", rejected.decision());
        assertTrue(rejected.resultSummary().contains("点错了不用切房"));
        assertEquals("", danmakuFetcherService.getRoomId(), "被拒绝的连接指令绝不能执行");
        assertEquals(0, coordinator.pendingCount());

        assertEquals(1, capturedAudits.size());
        assertEquals("rejected", capturedAudits.get(0).get("decision"));
        @SuppressWarnings("unchecked")
        Map<String, Object> loggedArgs = (Map<String, Object>) capturedAudits.get(0).get("tool_args");
        assertFalse(loggedArgs.containsKey("cookie"));
        assertEquals(true, loggedArgs.get("cookieProvided"));
    }
}
