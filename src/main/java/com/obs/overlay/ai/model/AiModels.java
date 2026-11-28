package com.obs.overlay.ai.model;

import java.util.List;
import java.util.Map;

/**
 * 纯 Java AI 副驾驶核心领域模型集合。
 */
public final class AiModels {

    private AiModels() {
    }

    public enum ToolRiskLevel {
        LOW("low"),
        HIGH("high");

        private final String wireValue;

        ToolRiskLevel(String wireValue) {
            this.wireValue = wireValue;
        }

        public String getWireValue() {
            return wireValue;
        }
    }

    public record SupabaseUser(String id, String email) {
    }

    public record UserAiConfigPublic(
            String provider,
            String baseUrl,
            String modelId,
            boolean hasApiKey,
            String apiKeyHint,
            String obsBackendUrl,
            boolean autoApproveLowRisk,
            String customSystemPrompt,
            String updatedAt
    ) {
    }

    public record LoadedUserAiConfig(
            UserAiConfigPublic publicConfig,
            String decryptedApiKey,
            boolean configured,
            String decryptError
    ) {
    }

    public record UserModelConfigInput(
            String provider,
            String baseUrl,
            String modelId,
            String apiKey
    ) {
    }

    public record ConnectivityTestResult(
            boolean ok,
            long latencyMs,
            String replyPreview,
            String model,
            String provider,
            String error
    ) {
    }

    public record SkillDefinition(
            String id,
            String name,
            String description,
            List<String> triggers,
            List<String> recommendedTools,
            String instructions,
            String filePath,
            String loadedAt
    ) {
    }

    public record PendingApprovalPayload(
            String approvalId,
            String threadId,
            String toolCallId,
            String toolName,
            Map<String, Object> toolArgs,
            String argsSummary,
            String riskLevel,
            String impactSummary,
            String createdAt
    ) {
    }

    public record ChatTurnMessage(String role, String content) {
    }
}
