package com.obs.overlay.ai.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.obs.overlay.ai.model.AiModels.ChatTurnMessage;
import com.obs.overlay.ai.model.AiModels.PendingApprovalPayload;
import com.obs.overlay.ai.model.AiModels.ToolRiskLevel;
import com.obs.overlay.ai.model.AiModels.UserModelConfigInput;
import com.obs.overlay.ai.model.DynamicModelProviderFactory;
import com.obs.overlay.ai.skills.SkillRegistryService;
import com.obs.overlay.ai.tools.ObsToolDefinition;
import com.obs.overlay.ai.tools.ObsToolRegistry;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 纯 Java 流式 Tool-Calling 智能体编排核心（替代原 {@code @earendil-works/pi-agent-core} + {@code obs-agent.ts}）。
 *
 * <p>完整驱动：动态 System Prompt + Skills 注入 → 流式 Token 输出 → 多轮 Tool Calling →
 * {@link ToolApprovalCoordinator} 风险分级审批拦截（高风险即刻暂停并推送审批卡片）→ 最终中文总结。
 */
@Service
public class ObsAgentOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(ObsAgentOrchestrator.class);
    private static final int MAX_TOOL_ROUNDS = 8;
    private static final int MAX_HISTORY_MESSAGES = 16;
    private static final long MODEL_TURN_TIMEOUT_SECONDS = 95;
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final String BASE_SYSTEM_PROMPT = """
            你是运行在 OBS 浏览器停靠栏（Custom Browser Dock）内的 **OBS Live Overlay Kit AI 智能操控副驾驶**。
            你的职责是理解主播用自然语言描述的画面、计时器、弹幕风控、互动 PK、网易云音乐或云端场景预设修改需求，精准调用业务工具操作 OBS 后端，并用简洁、专业、易读的中文汇报结果。

            ## 核心操作准则
            1. **工具优先、拒绝空谈**：当主播提出明确修改诉求（如切换极简模式、调整倒计时、开启 PK、配置屏蔽词/防刷屏、保存预设等）时，直接调用对应的工具执行，不要只口头指导主播自己点按钮。
            2. **先查后改（不确定时）**：若需要了解当前状态、已有屏蔽词、本地 PK 素材路径再做决定，先调用 `obs_get_all_status` 或 `obs_scan_pk_assets`。
            3. **数字时钟单一数据源规范**：修改时钟显示时，调用 `timer_control`（`action: "clock"`），仅通过 `format`（如 `HH:mm:ss`、`HH:mm`、`hh:mm:ss a`、`hh:mm a`、`yyyy-MM-dd HH:mm:ss`）和 `timeZone`（如 `Asia/Shanghai`）控制格式与时区。
            4. **风险分级与安全边界**：
               - 低风险操作（查询状态、更新视觉/主题/极简模式、计时器启动/暂停/设时间/加减秒/改时钟格式、PK 规则配置、模拟状态/弹幕、单个屏蔽词增删、防刷屏与联动配置、音乐挂件配置、保存云端预设）在开启自动执行时会直接生效。
               - 高风险操作（重置计时器、切换正/倒计时模式、清零或停止 PK、全量覆盖/清空屏蔽词、连接/切换/断开直播间弹幕流、应用云端预设覆盖当前配置）会由系统自动暂停并弹出审批卡片等待主播点击确认；你只需如实调用对应工具，绝不绕过审批。
               - 绝对禁止在任何对话回复中回显或记录 B 站 Cookie、API Key 等敏感凭据。
            5. **紧凑 Dock 风格回复**：回复适配 320px~460px 窄屏侧边栏，言简意赅、重点突出，可用简短要点列出已生效项。
            """;

    public record ChatRunRequest(
            String threadId,
            String userId,
            String accessToken,
            String obsBackendUrl,
            boolean autoApproveLowRisk,
            String customSystemPrompt,
            UserModelConfigInput modelConfig,
            String userMessage,
            List<ChatTurnMessage> history,
            Collection<String> enabledSkillIds,
            Collection<String> disabledSkillIds
    ) {
    }

    public interface AgentEventListener {
        void onTextDelta(String delta);

        void onToolStart(String toolCallId, String toolName, String riskLevel, String argsSummary, Map<String, Object> auditArgs);

        void onToolResult(String toolCallId, String toolName, boolean ok, String riskLevel, String summary, Object data);

        void onApprovalRequired(PendingApprovalPayload approval);

        void onError(String message);

        void onDone(String threadId, boolean awaitingApproval, PendingApprovalPayload pendingApproval);
    }

    private final DynamicModelProviderFactory modelProviderFactory;
    private final ObsToolRegistry toolRegistry;
    private final ToolApprovalCoordinator approvalCoordinator;
    private final SkillRegistryService skillRegistryService;
    private final ObjectMapper objectMapper;

    public ObsAgentOrchestrator(DynamicModelProviderFactory modelProviderFactory,
                                ObsToolRegistry toolRegistry,
                                ToolApprovalCoordinator approvalCoordinator,
                                SkillRegistryService skillRegistryService,
                                ObjectMapper objectMapper) {
        this.modelProviderFactory = modelProviderFactory;
        this.toolRegistry = toolRegistry;
        this.approvalCoordinator = approvalCoordinator;
        this.skillRegistryService = skillRegistryService;
        this.objectMapper = objectMapper;
    }

    public void runChatTurn(ChatRunRequest request, AgentEventListener listener) {
        String threadId = (request.threadId() == null || request.threadId().isBlank())
                ? UUID.randomUUID().toString()
                : request.threadId().trim();
        try {
            DynamicModelProviderFactory.ResolvedModelPair modelPair =
                    modelProviderFactory.createModels(request.modelConfig());
            runWithStreamingModel(threadId, request, modelPair.streamingModel(), listener);
        } catch (Exception ex) {
            log.warn("[ObsAgent] Chat turn failed (threadId={}): {}", threadId, ex.getMessage());
            listener.onError(extractMessage(ex));
            listener.onDone(threadId, false, null);
        }
    }

    /**
     * 供核心调用与单元测试注入自定义 {@link StreamingChatLanguageModel} 的多轮流式执行循环。
     */
    public void runWithStreamingModel(String threadId,
                                      ChatRunRequest request,
                                      StreamingChatLanguageModel streamingModel,
                                      AgentEventListener listener) {
        String systemPrompt = buildSystemPrompt(
                request.enabledSkillIds(),
                request.disabledSkillIds(),
                request.customSystemPrompt()
        );

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(SystemMessage.from(systemPrompt));

        if (request.history() != null && !request.history().isEmpty()) {
            List<ChatTurnMessage> hist = request.history();
            int start = Math.max(0, hist.size() - MAX_HISTORY_MESSAGES);
            for (int i = start; i < hist.size(); i++) {
                ChatTurnMessage m = hist.get(i);
                if (m == null || m.content() == null || m.content().isBlank()) {
                    continue;
                }
                if ("assistant".equalsIgnoreCase(m.role())) {
                    messages.add(AiMessage.from(m.content()));
                } else if ("user".equalsIgnoreCase(m.role())) {
                    messages.add(UserMessage.from(m.content()));
                }
            }
        }
        messages.add(UserMessage.from(request.userMessage()));

        List<ToolSpecification> specs = toolRegistry.getToolSpecifications();
        AtomicBoolean anyTextEmitted = new AtomicBoolean(false);

        for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
            AtomicBoolean roundTextEmitted = new AtomicBoolean(false);
            AiMessage aiMessage = invokeStreamingRound(streamingModel, messages, specs, delta -> {
                if (delta != null && !delta.isEmpty()) {
                    anyTextEmitted.set(true);
                    roundTextEmitted.set(true);
                    listener.onTextDelta(delta);
                }
            });

            // 某些供应商（或非流式回退）只在 onComplete 返回完整文本
            if (!roundTextEmitted.get() && aiMessage.text() != null && !aiMessage.text().isBlank()
                    && !aiMessage.hasToolExecutionRequests()) {
                anyTextEmitted.set(true);
                listener.onTextDelta(aiMessage.text());
            }

            messages.add(aiMessage);

            if (!aiMessage.hasToolExecutionRequests()) {
                listener.onDone(threadId, false, null);
                return;
            }

            for (ToolExecutionRequest toolReq : aiMessage.toolExecutionRequests()) {
                String callId = (toolReq.id() == null || toolReq.id().isBlank())
                        ? "call_" + UUID.randomUUID().toString().substring(0, 8)
                        : toolReq.id();
                String toolName = toolReq.name();
                Map<String, Object> rawArgs = parseArgumentsJson(toolReq.arguments());

                // 先预检风险与脱敏摘要以便给前端渲染 tool-start
                String riskForStart = ToolRiskLevel.LOW.getWireValue();
                String argsSummaryForStart = "";
                Map<String, Object> auditArgsForStart = rawArgs;
                try {
                    ObsToolDefinition.InspectedToolCall preview = toolRegistry.inspect(toolName, rawArgs);
                    riskForStart = preview.riskLevel().getWireValue();
                    argsSummaryForStart = preview.argsSummary();
                    auditArgsForStart = preview.auditArgs();
                } catch (Exception ignored) {
                    // 参数校验错误将在下方 dispatch 时统一返回给模型自纠
                }

                listener.onToolStart(callId, toolName, riskForStart, argsSummaryForStart, auditArgsForStart);

                try {
                    ToolApprovalCoordinator.DispatchOutcome outcome = approvalCoordinator.evaluateAndDispatch(
                            new ToolApprovalCoordinator.DispatchRequest(
                                    threadId,
                                    callId,
                                    request.userId(),
                                    request.accessToken(),
                                    request.obsBackendUrl(),
                                    request.autoApproveLowRisk(),
                                    request.userMessage(),
                                    request.modelConfig(),
                                    toolName,
                                    rawArgs
                            )
                    );

                    if (outcome.awaitingApproval()) {
                        listener.onApprovalRequired(outcome.pendingApproval());
                        if (!anyTextEmitted.get()) {
                            listener.onTextDelta("检测到高风险操作「" + outcome.impactSummary() + "」，已暂停执行，请在下方审批卡片中点击确认或拒绝。");
                        }
                        listener.onDone(threadId, true, outcome.pendingApproval());
                        return;
                    }

                    listener.onToolResult(
                            callId,
                            toolName,
                            true,
                            outcome.riskLevel().getWireValue(),
                            outcome.resultSummary(),
                            outcome.resultData()
                    );

                    Map<String, Object> toolPayload = new LinkedHashMap<>();
                    toolPayload.put("ok", true);
                    toolPayload.put("summary", outcome.resultSummary());
                    toolPayload.put("data", outcome.resultData());
                    messages.add(ToolExecutionResultMessage.from(toolReq, toJsonSafe(toolPayload)));
                } catch (Exception ex) {
                    String errMsg = extractMessage(ex);
                    listener.onToolResult(callId, toolName, false, riskForStart, "工具执行失败：" + errMsg, null);
                    Map<String, Object> errPayload = new LinkedHashMap<>();
                    errPayload.put("ok", false);
                    errPayload.put("error", errMsg);
                    messages.add(ToolExecutionResultMessage.from(toolReq, toJsonSafe(errPayload)));
                }
            }
        }

        listener.onTextDelta("\n（已达到单轮最大工具调用步数上限，请确认当前状态或继续下达指令。）");
        listener.onDone(threadId, false, null);
    }

    public String buildSystemPrompt(Collection<String> enabledSkillIds,
                                    Collection<String> disabledSkillIds,
                                    String customSystemPrompt) {
        StringBuilder sb = new StringBuilder(BASE_SYSTEM_PROMPT.trim());
        String skillsSection = skillRegistryService.buildSystemPromptSection(enabledSkillIds, disabledSkillIds, false);
        if (!skillsSection.isBlank()) {
            sb.append("\n\n").append(skillsSection);
        }
        if (customSystemPrompt != null && !customSystemPrompt.isBlank()) {
            sb.append("\n\n## 主播自定义附加规则（Custom System Prompt）\n")
                    .append(customSystemPrompt.trim());
        }
        return sb.toString();
    }

    private AiMessage invokeStreamingRound(StreamingChatLanguageModel model,
                                           List<ChatMessage> messages,
                                           List<ToolSpecification> specs,
                                           java.util.function.Consumer<String> onToken) {
        CompletableFuture<AiMessage> future = new CompletableFuture<>();
        StreamingResponseHandler<AiMessage> handler = new StreamingResponseHandler<>() {
            @Override
            public void onNext(String token) {
                onToken.accept(token);
            }

            @Override
            public void onComplete(Response<AiMessage> response) {
                AiMessage msg = (response != null && response.content() != null)
                        ? response.content()
                        : AiMessage.from("");
                future.complete(msg);
            }

            @Override
            public void onError(Throwable error) {
                future.completeExceptionally(error);
            }
        };

        if (specs == null || specs.isEmpty()) {
            model.generate(messages, handler);
        } else {
            model.generate(messages, specs, handler);
        }

        try {
            return future.get(MODEL_TURN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            throw new IllegalStateException("大模型流式响应超时或异常：" + extractMessage(cause), cause);
        }
    }

    private Map<String, Object> parseArgumentsJson(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(rawJson, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ex) {
            throw new IllegalArgumentException("无法解析模型传入的工具 JSON 参数：" + ex.getMessage(), ex);
        }
    }

    private String toJsonSafe(Object obj) {
        try {
            String json = objectMapper.writeValueAsString(obj);
            if (json.length() > 16000) {
                return json.substring(0, 16000) + "...(truncated)";
            }
            return json;
        } catch (Exception ex) {
            return "{\"ok\":true}";
        }
    }

    private static String extractMessage(Throwable ex) {
        Throwable cur = ex;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return (cur.getMessage() != null && !cur.getMessage().isBlank())
                ? cur.getMessage()
                : ex.getClass().getSimpleName();
    }
}
