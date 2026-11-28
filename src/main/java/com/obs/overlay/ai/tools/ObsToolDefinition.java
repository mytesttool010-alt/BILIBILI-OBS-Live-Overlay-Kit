package com.obs.overlay.ai.tools;

import com.obs.overlay.ai.model.AiModels.ToolRiskLevel;
import com.obs.overlay.ai.security.SupabaseRlsClient;
import dev.langchain4j.agent.tool.ToolSpecification;

import java.util.Map;

/**
 * OBS AI 业务工具统一抽象接口（支持参数强校验、动态高低风险分级、影响描述与审计日志脱敏）。
 */
public interface ObsToolDefinition {

    String name();

    String label();

    ToolSpecification specification();

    /**
     * 校验并规范化来自大模型的原始参数；参数不合法时抛出 {@link IllegalArgumentException}。
     */
    Map<String, Object> validateAndNormalize(Map<String, Object> rawArgs);

    /**
     * 结合参数动态判定该次调用的风险等级（LOW / HIGH）。
     */
    ToolRiskLevel resolveRiskLevel(Map<String, Object> normalizedArgs);

    String describeImpact(Map<String, Object> normalizedArgs);

    String summarizeArgs(Map<String, Object> normalizedArgs);

    /**
     * 生成可安全落库至 {@code agent_audit_logs} 及展示给前端的脱敏参数对象。
     */
    default Map<String, Object> sanitizeArgsForAudit(Map<String, Object> normalizedArgs) {
        return normalizedArgs;
    }

    ToolExecutionResult execute(Map<String, Object> normalizedArgs, ToolExecutionContext context);

    record ToolExecutionContext(
            ObsControlGateway gateway,
            SupabaseRlsClient supabaseClient,
            String userId,
            String accessToken,
            String obsBackendUrl
    ) {
    }

    record ToolExecutionResult(String summary, Object data) {
    }

    record InspectedToolCall(
            ObsToolDefinition tool,
            Map<String, Object> parsedArgs,
            ToolRiskLevel riskLevel,
            String impactSummary,
            String argsSummary,
            Map<String, Object> auditArgs
    ) {
    }
}
