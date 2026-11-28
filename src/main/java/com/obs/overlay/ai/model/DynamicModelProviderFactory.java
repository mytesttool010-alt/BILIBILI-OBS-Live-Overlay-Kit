package com.obs.overlay.ai.model;

import com.obs.overlay.ai.model.AiModels.ConnectivityTestResult;
import com.obs.overlay.ai.model.AiModels.UserModelConfigInput;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.anthropic.AnthropicChatModel;
import dev.langchain4j.model.anthropic.AnthropicStreamingChatModel;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import dev.langchain4j.model.googleai.GoogleAiGeminiStreamingChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import dev.langchain4j.model.output.Response;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Locale;

/**
 * 运行时动态多供应商模型路由器（替代原 {@code pi-ai} 与 {@code model-provider.ts}）。
 *
 * <p>严禁写死静态大模型 Bean：每次请求按当前用户的加密配置动态构建对应提供商的
 * {@link StreamingChatLanguageModel} 与 {@link ChatLanguageModel}，支持随时热切换提供商、
 * Model ID、API Key 与自定义 Base URL（DeepSeek / 硅基流动 / OneAPI / 本地 Ollama / vLLM 等）。
 */
@Service
public class DynamicModelProviderFactory {

    private static final String DEFAULT_OPENAI_BASE_URL = "https://api.openai.com/v1";
    private static final String DEFAULT_ANTHROPIC_BASE_URL = "https://api.anthropic.com/v1/";
    private static final String OLLAMA_FALLBACK_KEY = "ollama-local-key";

    private static final Duration CHAT_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(15);

    public record ResolvedModelPair(
            String provider,
            String modelId,
            String effectiveBaseUrl,
            StreamingChatLanguageModel streamingModel,
            ChatLanguageModel chatModel
    ) {
    }

    /**
     * 按用户请求配置动态构建流式与同步模型实例。
     */
    public ResolvedModelPair createModels(UserModelConfigInput input) {
        ValidatedConfig cfg = validateAndNormalize(input);

        StreamingChatLanguageModel streaming;
        ChatLanguageModel sync;

        switch (cfg.provider()) {
            case "openai" -> {
                String baseUrl = cfg.baseUrl().isEmpty() ? DEFAULT_OPENAI_BASE_URL : cfg.baseUrl();
                streaming = OpenAiStreamingChatModel.builder()
                        .apiKey(cfg.apiKey())
                        .modelName(cfg.modelId())
                        .baseUrl(baseUrl)
                        .timeout(CHAT_TIMEOUT)
                        .build();
                sync = OpenAiChatModel.builder()
                        .apiKey(cfg.apiKey())
                        .modelName(cfg.modelId())
                        .baseUrl(baseUrl)
                        .timeout(CHAT_TIMEOUT)
                        .maxRetries(1)
                        .build();
                return new ResolvedModelPair(cfg.provider(), cfg.modelId(), baseUrl, streaming, sync);
            }
            case "anthropic" -> {
                String baseUrl = cfg.baseUrl().isEmpty()
                        ? DEFAULT_ANTHROPIC_BASE_URL
                        : ensureTrailingSlash(cfg.baseUrl());
                streaming = AnthropicStreamingChatModel.builder()
                        .apiKey(cfg.apiKey())
                        .modelName(cfg.modelId())
                        .baseUrl(baseUrl)
                        .timeout(CHAT_TIMEOUT)
                        .maxTokens(4096)
                        .build();
                sync = AnthropicChatModel.builder()
                        .apiKey(cfg.apiKey())
                        .modelName(cfg.modelId())
                        .baseUrl(baseUrl)
                        .timeout(CHAT_TIMEOUT)
                        .maxTokens(4096)
                        .maxRetries(1)
                        .build();
                return new ResolvedModelPair(cfg.provider(), cfg.modelId(), baseUrl, streaming, sync);
            }
            case "google" -> {
                streaming = GoogleAiGeminiStreamingChatModel.builder()
                        .apiKey(cfg.apiKey())
                        .modelName(cfg.modelId())
                        .timeout(CHAT_TIMEOUT)
                        .maxOutputTokens(4096)
                        .maxRetries(1)
                        .build();
                sync = GoogleAiGeminiChatModel.builder()
                        .apiKey(cfg.apiKey())
                        .modelName(cfg.modelId())
                        .timeout(CHAT_TIMEOUT)
                        .maxOutputTokens(4096)
                        .maxRetries(1)
                        .build();
                return new ResolvedModelPair(cfg.provider(), cfg.modelId(), "", streaming, sync);
            }
            case "openai-compatible" -> {
                String baseUrl = cfg.baseUrl();
                streaming = OpenAiStreamingChatModel.builder()
                        .apiKey(cfg.apiKey())
                        .modelName(cfg.modelId())
                        .baseUrl(baseUrl)
                        .timeout(CHAT_TIMEOUT)
                        .build();
                sync = OpenAiChatModel.builder()
                        .apiKey(cfg.apiKey())
                        .modelName(cfg.modelId())
                        .baseUrl(baseUrl)
                        .timeout(CHAT_TIMEOUT)
                        .maxRetries(1)
                        .build();
                return new ResolvedModelPair(cfg.provider(), cfg.modelId(), baseUrl, streaming, sync);
            }
            default -> throw new IllegalArgumentException("不支持的模型提供商：" + cfg.provider());
        }
    }

    /**
     * 发送最小化 "Ping" 连通性测试请求（15 秒超时，0 重试），用于前端「⚡ 测试连通性」按钮。
     */
    public ConnectivityTestResult testConnectivity(UserModelConfigInput input) {
        long startedAt = System.currentTimeMillis();
        String provider = input == null || input.provider() == null ? "openai" : input.provider().trim().toLowerCase(Locale.ROOT);
        String modelId = input == null || input.modelId() == null ? "" : input.modelId().trim();

        try {
            ValidatedConfig cfg = validateAndNormalize(input);
            ChatLanguageModel probeModel = buildProbeModel(cfg);

            Response<AiMessage> response = probeModel.generate(List.of(
                    SystemMessage.from("You are a connectivity probe. Reply briefly with OK only."),
                    UserMessage.from("Ping")
            ));

            long latencyMs = System.currentTimeMillis() - startedAt;
            String text = (response != null && response.content() != null && response.content().text() != null)
                    ? response.content().text().trim()
                    : "OK";
            if (text.length() > 80) {
                text = text.substring(0, 80);
            }
            return new ConnectivityTestResult(true, latencyMs, text.isEmpty() ? "OK" : text, cfg.modelId(), cfg.provider(), null);
        } catch (Exception ex) {
            long latencyMs = System.currentTimeMillis() - startedAt;
            String message = extractRootMessage(ex);
            return new ConnectivityTestResult(false, latencyMs, null, modelId, provider, message);
        }
    }

    private ChatLanguageModel buildProbeModel(ValidatedConfig cfg) {
        return switch (cfg.provider()) {
            case "openai" -> OpenAiChatModel.builder()
                    .apiKey(cfg.apiKey())
                    .modelName(cfg.modelId())
                    .baseUrl(cfg.baseUrl().isEmpty() ? DEFAULT_OPENAI_BASE_URL : cfg.baseUrl())
                    .timeout(PROBE_TIMEOUT)
                    .maxTokens(24)
                    .maxRetries(0)
                    .build();
            case "anthropic" -> AnthropicChatModel.builder()
                    .apiKey(cfg.apiKey())
                    .modelName(cfg.modelId())
                    .baseUrl(cfg.baseUrl().isEmpty() ? DEFAULT_ANTHROPIC_BASE_URL : ensureTrailingSlash(cfg.baseUrl()))
                    .timeout(PROBE_TIMEOUT)
                    .maxTokens(24)
                    .maxRetries(0)
                    .build();
            case "google" -> GoogleAiGeminiChatModel.builder()
                    .apiKey(cfg.apiKey())
                    .modelName(cfg.modelId())
                    .timeout(PROBE_TIMEOUT)
                    .maxOutputTokens(24)
                    .maxRetries(0)
                    .build();
            case "openai-compatible" -> OpenAiChatModel.builder()
                    .apiKey(cfg.apiKey())
                    .modelName(cfg.modelId())
                    .baseUrl(cfg.baseUrl())
                    .timeout(PROBE_TIMEOUT)
                    .maxTokens(24)
                    .maxRetries(0)
                    .build();
            default -> throw new IllegalArgumentException("不支持的模型提供商：" + cfg.provider());
        };
    }

    private ValidatedConfig validateAndNormalize(UserModelConfigInput input) {
        if (input == null) {
            throw new IllegalArgumentException("模型配置不能为空。");
        }
        String provider = input.provider() == null ? "openai" : input.provider().trim().toLowerCase(Locale.ROOT);
        String modelId = input.modelId() == null ? "" : input.modelId().trim();
        String baseUrl = input.baseUrl() == null ? "" : input.baseUrl().trim().replaceAll("/+$", "");
        String rawApiKey = input.apiKey() == null ? "" : input.apiKey().trim();

        if (modelId.isEmpty()) {
            throw new IllegalArgumentException("模型名称（Model ID）不能为空。");
        }
        if ("openai-compatible".equals(provider)) {
            if (baseUrl.isEmpty()) {
                throw new IllegalArgumentException(
                        "使用 OpenAI-Compatible 模式时必须填写 Base URL（例如 https://api.deepseek.com/v1 或 http://localhost:11434/v1）。"
                );
            }
            String effectiveKey = rawApiKey.isEmpty() ? OLLAMA_FALLBACK_KEY : rawApiKey;
            return new ValidatedConfig(provider, baseUrl, modelId, effectiveKey);
        }

        if (rawApiKey.isEmpty()) {
            throw new IllegalArgumentException("请先在「个人 API 与模型设置」中填写对应提供商的 API Key。");
        }
        return new ValidatedConfig(provider, baseUrl, modelId, rawApiKey);
    }

    private static String ensureTrailingSlash(String url) {
        return url.endsWith("/") ? url : url + "/";
    }

    private static String extractRootMessage(Throwable ex) {
        Throwable cur = ex;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return (cur.getMessage() != null && !cur.getMessage().isBlank())
                ? cur.getMessage()
                : ex.getClass().getSimpleName();
    }

    private record ValidatedConfig(String provider, String baseUrl, String modelId, String apiKey) {
    }
}
