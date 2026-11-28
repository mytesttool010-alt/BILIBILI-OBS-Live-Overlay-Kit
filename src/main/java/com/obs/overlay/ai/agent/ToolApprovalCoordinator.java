package com.obs.overlay.ai.agent;

import com.obs.overlay.ai.model.AiModels.PendingApprovalPayload;
import com.obs.overlay.ai.model.AiModels.ToolRiskLevel;
import com.obs.overlay.ai.model.AiModels.UserModelConfigInput;
import com.obs.overlay.ai.model.DynamicModelProviderFactory;
import com.obs.overlay.ai.security.SupabaseRlsClient;
import com.obs.overlay.ai.security.UnauthorizedException;
import com.obs.overlay.ai.tools.ObsControlGateway;
import com.obs.overlay.ai.tools.ObsToolDefinition;
import com.obs.overlay.ai.tools.ObsToolRegistry;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Human-in-the-Loop (HITL) 工具风险审批状态机与审计落库协调器（替代原 LangGraph interrupt/resume）。
 *
 * <p>职责：
 * <ul>
 *   <li>低风险且开启 {@code autoApproveLowRisk}：立即执行工具并写入 {@code decision='auto'} 审计日志；</li>
 *   <li>高风险或关闭 {@code autoApproveLowRisk}：<strong>绝不执行工具</strong>，挂起请求并持久化至内存
 *       {@link ConcurrentHashMap}（带过期自动清理），返回 {@link PendingApprovalPayload} 交由前端渲染审批卡片；</li>
 *   <li>审批恢复（{@link #resolveApproval}）：严格校验 {@code userId} 归属，批准后执行并写入 {@code decision='approved'}，
 *       拒绝时安全终止并写入 {@code decision='rejected'}，随后调用用户模型生成简短中文结果总结。</li>
 * </ul>
 */
@Service
public class ToolApprovalCoordinator {

    private static final Logger log = LoggerFactory.getLogger(ToolApprovalCoordinator.class);
    private static final Duration PENDING_TTL = Duration.ofMinutes(30);

    @FunctionalInterface
    public interface AuditLogSink {
        void record(String accessToken, Map<String, Object> auditRow);
    }

    @FunctionalInterface
    public interface SummaryGenerator {
        String summarize(UserModelConfigInput modelConfig, String systemPrompt, String userPrompt);
    }

    public record DispatchRequest(
            String threadId,
            String toolCallId,
            String userId,
            String accessToken,
            String obsBackendUrl,
            boolean autoApproveLowRisk,
            String originalPrompt,
            UserModelConfigInput modelConfig,
            String toolName,
            Map<String, Object> rawArgs
    ) {
    }

    public record DispatchOutcome(
            boolean executed,
            boolean awaitingApproval,
            String toolName,
            ToolRiskLevel riskLevel,
            String impactSummary,
            String argsSummary,
            Map<String, Object> auditArgs,
            String resultSummary,
            Object resultData,
            PendingApprovalPayload pendingApproval
    ) {
    }

    public record ApprovalResolutionResult(
            boolean ok,
            String threadId,
            boolean approved,
            String status,
            String decision,
            String toolName,
            String argsSummary,
            String resultSummary,
            Object resultData,
            String errorMessage,
            String agentSummary
    ) {
    }

    private record StoredPendingApproval(
            String threadId,
            String userId,
            String obsBackendUrl,
            String originalPrompt,
            UserModelConfigInput modelConfig,
            ObsToolDefinition tool,
            Map<String, Object> parsedArgs,
            Map<String, Object> auditArgs,
            ToolRiskLevel riskLevel,
            String impactSummary,
            String argsSummary,
            PendingApprovalPayload payload,
            Instant createdAt
    ) {
    }

    private final ObsToolRegistry toolRegistry;
    private final ObsControlGateway gateway;
    private final SupabaseRlsClient supabaseClient;
    private final AuditLogSink auditLogSink;
    private final SummaryGenerator summaryGenerator;
    private final ConcurrentHashMap<String, StoredPendingApproval> pendingApprovals = new ConcurrentHashMap<>();

    @Autowired
    public ToolApprovalCoordinator(ObsToolRegistry toolRegistry,
                                   ObsControlGateway gateway,
                                   SupabaseRlsClient supabaseClient,
                                   DynamicModelProviderFactory modelProviderFactory) {
        this(
                toolRegistry,
                gateway,
                supabaseClient,
                supabaseClient::insertAuditLogSafe,
                (modelConfig, sysPrompt, usrPrompt) -> defaultGenerateSummary(modelProviderFactory, modelConfig, sysPrompt, usrPrompt)
        );
    }

    public ToolApprovalCoordinator(ObsToolRegistry toolRegistry,
                                   ObsControlGateway gateway,
                                   SupabaseRlsClient supabaseClient,
                                   AuditLogSink auditLogSink,
                                   SummaryGenerator summaryGenerator) {
        this.toolRegistry = toolRegistry;
        this.gateway = gateway;
        this.supabaseClient = supabaseClient;
        this.auditLogSink = auditLogSink == null ? (t, r) -> {} : auditLogSink;
        this.summaryGenerator = summaryGenerator;
    }

    /**
     * 评估单个工具调用的风险等级：低风险自动执行，高风险挂起等待主播审批。
     */
    public DispatchOutcome evaluateAndDispatch(DispatchRequest req) {
        evictExpiredPendingApprovals();

        ObsToolDefinition.InspectedToolCall inspected = toolRegistry.inspect(req.toolName(), req.rawArgs());
        boolean shouldAutoExecute = inspected.riskLevel() == ToolRiskLevel.LOW && req.autoApproveLowRisk();

        if (shouldAutoExecute) {
            ObsToolDefinition.ToolExecutionContext execCtx = new ObsToolDefinition.ToolExecutionContext(
                    gateway, supabaseClient, req.userId(), req.accessToken(), req.obsBackendUrl()
            );
            ObsToolDefinition.ToolExecutionResult execResult = inspected.tool().execute(inspected.parsedArgs(), execCtx);

            writeAuditLog(
                    req.accessToken(),
                    req.userId(),
                    req.threadId(),
                    inspected.tool().name(),
                    inspected.auditArgs(),
                    inspected.riskLevel(),
                    "auto",
                    execResult.summary()
            );

            return new DispatchOutcome(
                    true,
                    false,
                    inspected.tool().name(),
                    inspected.riskLevel(),
                    inspected.impactSummary(),
                    inspected.argsSummary(),
                    inspected.auditArgs(),
                    execResult.summary(),
                    execResult.data(),
                    null
            );
        }

        // 高风险或用户关闭低风险自动执行：绝不执行，保存挂起态并向前端抛出审批卡片
        Instant now = Instant.now();
        PendingApprovalPayload payload = new PendingApprovalPayload(
                UUID.randomUUID().toString(),
                req.threadId(),
                req.toolCallId(),
                inspected.tool().name(),
                inspected.auditArgs(),
                inspected.argsSummary(),
                inspected.riskLevel().getWireValue(),
                inspected.impactSummary(),
                now.toString()
        );

        StoredPendingApproval stored = new StoredPendingApproval(
                req.threadId(),
                req.userId(),
                req.obsBackendUrl(),
                req.originalPrompt(),
                req.modelConfig(),
                inspected.tool(),
                inspected.parsedArgs(),
                inspected.auditArgs(),
                inspected.riskLevel(),
                inspected.impactSummary(),
                inspected.argsSummary(),
                payload,
                now
        );
        pendingApprovals.put(req.threadId(), stored);

        log.info("[HITL] Suspended {} tool '{}' (threadId={}, userId={}) awaiting user approval.",
                inspected.riskLevel(), inspected.tool().name(), req.threadId(), req.userId());

        return new DispatchOutcome(
                false,
                true,
                inspected.tool().name(),
                inspected.riskLevel(),
                inspected.impactSummary(),
                inspected.argsSummary(),
                inspected.auditArgs(),
                "等待主播确认高风险操作：" + inspected.impactSummary(),
                null,
                payload
        );
    }

    /**
     * 主播点击「批准执行」或「拒绝」后的恢复入口：校验 userId 归属，执行或中止，记录审计日志并返回自然语言总结。
     */
    public ApprovalResolutionResult resolveApproval(String threadId,
                                                    String userId,
                                                    String accessToken,
                                                    boolean approved,
                                                    String note,
                                                    UserModelConfigInput fallbackModelConfig) {
        evictExpiredPendingApprovals();

        if (threadId == null || threadId.isBlank()) {
            throw new IllegalArgumentException("threadId 不能为空");
        }
        StoredPendingApproval stored = pendingApprovals.get(threadId);
        if (stored == null) {
            throw new IllegalArgumentException("未找到对应的待审批请求，可能已被处理或已过期。");
        }
        if (stored.userId() != null && !stored.userId().equals(userId)) {
            throw new UnauthorizedException("无权审批其他用户的操作请求。");
        }
        // 原子移除，防止前端并发重复点击导致二次执行
        if (!pendingApprovals.remove(threadId, stored)) {
            throw new IllegalArgumentException("该审批请求已被其他请求处理。");
        }

        UserModelConfigInput effectiveModelConfig = fallbackModelConfig != null
                ? fallbackModelConfig
                : stored.modelConfig();

        if (!approved) {
            String cleanNote = note == null ? "" : note.trim();
            String rejectedSummary = "主播已拒绝执行：" + stored.impactSummary()
                    + (cleanNote.isEmpty() ? "" : "（备注：" + cleanNote + "）");

            writeAuditLog(
                    accessToken,
                    userId,
                    threadId,
                    stored.tool().name(),
                    stored.auditArgs(),
                    stored.riskLevel(),
                    "rejected",
                    rejectedSummary
            );

            String agentSummary = buildPostApprovalSummary(
                    effectiveModelConfig,
                    stored,
                    false,
                    rejectedSummary,
                    null
            );

            return new ApprovalResolutionResult(
                    true,
                    threadId,
                    false,
                    "rejected",
                    "rejected",
                    stored.tool().name(),
                    stored.argsSummary(),
                    rejectedSummary,
                    null,
                    null,
                    agentSummary
            );
        }

        // 主播已批准：立即执行挂起工具并写审计日志
        try {
            ObsToolDefinition.ToolExecutionContext execCtx = new ObsToolDefinition.ToolExecutionContext(
                    gateway, supabaseClient, userId, accessToken, stored.obsBackendUrl()
            );
            ObsToolDefinition.ToolExecutionResult execResult = stored.tool().execute(stored.parsedArgs(), execCtx);

            writeAuditLog(
                    accessToken,
                    userId,
                    threadId,
                    stored.tool().name(),
                    stored.auditArgs(),
                    stored.riskLevel(),
                    "approved",
                    execResult.summary()
            );

            String agentSummary = buildPostApprovalSummary(
                    effectiveModelConfig,
                    stored,
                    true,
                    execResult.summary(),
                    null
            );

            return new ApprovalResolutionResult(
                    true,
                    threadId,
                    true,
                    "executed",
                    "approved",
                    stored.tool().name(),
                    stored.argsSummary(),
                    execResult.summary(),
                    execResult.data(),
                    null,
                    agentSummary
            );
        } catch (Exception ex) {
            String errMsg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            String failedSummary = "已批准但执行失败：" + errMsg;

            writeAuditLog(
                    accessToken,
                    userId,
                    threadId,
                    stored.tool().name(),
                    stored.auditArgs(),
                    stored.riskLevel(),
                    "approved",
                    failedSummary
            );

            String agentSummary = buildPostApprovalSummary(
                    effectiveModelConfig,
                    stored,
                    true,
                    failedSummary,
                    errMsg
            );

            return new ApprovalResolutionResult(
                    false,
                    threadId,
                    true,
                    "error",
                    "approved",
                    stored.tool().name(),
                    stored.argsSummary(),
                    failedSummary,
                    null,
                    errMsg,
                    agentSummary
            );
        }
    }

    public Optional<PendingApprovalPayload> getPendingApproval(String threadId) {
        evictExpiredPendingApprovals();
        if (threadId == null || threadId.isBlank()) {
            return Optional.empty();
        }
        StoredPendingApproval stored = pendingApprovals.get(threadId);
        return stored == null ? Optional.empty() : Optional.of(stored.payload());
    }

    public int pendingCount() {
        evictExpiredPendingApprovals();
        return pendingApprovals.size();
    }

    private void writeAuditLog(String accessToken,
                               String userId,
                               String threadId,
                               String toolName,
                               Map<String, Object> auditArgs,
                               ToolRiskLevel riskLevel,
                               String decision,
                               String resultSummary) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("user_id", userId);
        row.put("thread_id", threadId);
        row.put("tool_name", toolName);
        row.put("tool_args", auditArgs == null ? Map.of() : auditArgs);
        row.put("risk_level", riskLevel.getWireValue());
        row.put("decision", decision);
        row.put("result_summary", truncate(resultSummary, 500));
        try {
            auditLogSink.record(accessToken, row);
        } catch (Exception ex) {
            log.warn("[HITL] Audit log sink threw exception: {}", ex.getMessage());
        }
    }

    private String buildPostApprovalSummary(UserModelConfigInput modelConfig,
                                            StoredPendingApproval stored,
                                            boolean approved,
                                            String resultSummary,
                                            String errorMessage) {
        String fallback = approved
                ? (errorMessage == null
                ? "已按您的确认完成操作：" + resultSummary + "。"
                : "您已批准执行，但执行时遇到异常：" + errorMessage + "。")
                : "好的，已取消高风险操作（" + stored.tool().label() + "），当前 OBS 状态保持不变。";

        if (summaryGenerator == null || modelConfig == null || modelConfig.modelId() == null || modelConfig.modelId().isBlank()) {
            return fallback;
        }
        try {
            String sys = "你是 OBS 直播操控 AI 副驾驶。请根据高风险操作的审批结果，用 1~2 句简洁、自然的中文向主播汇报最终状态，不要编造未发生的变更。";
            String usr = String.format(
                    "用户原始指令：%s\n工具：%s（%s）\n影响：%s\n审批结果：%s\n执行输出：%s",
                    stored.originalPrompt() == null ? "（无）" : stored.originalPrompt(),
                    stored.tool().name(),
                    stored.argsSummary(),
                    stored.impactSummary(),
                    approved ? "已批准" : "已拒绝",
                    resultSummary
            );
            String reply = summaryGenerator.summarize(modelConfig, sys, usr);
            return (reply != null && !reply.isBlank()) ? reply.trim() : fallback;
        } catch (Exception ex) {
            log.debug("[HITL] Post-approval LLM summary fell back to deterministic text: {}", ex.getMessage());
            return fallback;
        }
    }

    private static String defaultGenerateSummary(DynamicModelProviderFactory factory,
                                                 UserModelConfigInput modelConfig,
                                                 String systemPrompt,
                                                 String userPrompt) {
        if (factory == null || modelConfig == null) {
            return null;
        }
        DynamicModelProviderFactory.ResolvedModelPair pair = factory.createModels(modelConfig);
        ChatLanguageModel chatModel = pair.chatModel();
        Response<AiMessage> response = chatModel.generate(List.of(
                SystemMessage.from(systemPrompt),
                UserMessage.from(userPrompt)
        ));
        return (response != null && response.content() != null) ? response.content().text() : null;
    }

    private void evictExpiredPendingApprovals() {
        Instant cutoff = Instant.now().minus(PENDING_TTL);
        pendingApprovals.entrySet().removeIf(entry -> entry.getValue().createdAt().isBefore(cutoff));
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen - 3) + "...";
    }
}
