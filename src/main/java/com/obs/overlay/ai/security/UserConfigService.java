package com.obs.overlay.ai.security;

import com.obs.overlay.ai.config.AiEnvLoader;
import com.obs.overlay.ai.model.AiModels.LoadedUserAiConfig;
import com.obs.overlay.ai.model.AiModels.UserAiConfigPublic;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 读取、校验、加密并保存用户个人模型配置（透传用户 JWT 依赖 Supabase RLS）。
 */
@Service
public class UserConfigService {

    private static final Set<String> VALID_PROVIDERS = Set.of(
            "openai", "anthropic", "google", "openai-compatible"
    );

    private final SupabaseRlsClient supabaseClient;
    private final CryptoService cryptoService;
    private final AiEnvLoader envLoader;

    public record SaveConfigResult(
            UserAiConfigPublic publicConfig,
            boolean configured,
            String encryptionWarning
    ) {
    }

    public UserConfigService(SupabaseRlsClient supabaseClient,
                             CryptoService cryptoService,
                             AiEnvLoader envLoader) {
        this.supabaseClient = supabaseClient;
        this.cryptoService = cryptoService;
        this.envLoader = envLoader;
    }

    public LoadedUserAiConfig loadUserConfig(String accessToken, String userId) {
        String defaultObsUrl = envLoader.getDefaultObsBackendUrl();
        Optional<Map<String, Object>> rowOpt = supabaseClient.getUserAiConfig(accessToken, userId);

        if (rowOpt.isEmpty()) {
            UserAiConfigPublic defaults = new UserAiConfigPublic(
                    "openai", "", "gpt-4o-mini", false, "",
                    defaultObsUrl, true, "", null
            );
            return new LoadedUserAiConfig(defaults, "", false, null);
        }

        Map<String, Object> row = rowOpt.get();
        String provider = normalizeProvider(str(row.get("provider"), "openai"));
        String baseUrl = str(row.get("base_url"), "");
        String modelId = str(row.get("model_id"), "gpt-4o-mini");
        String encrypted = str(row.get("api_key_encrypted"), "");
        String apiKeyHint = str(row.get("api_key_hint"), "");
        String obsBackendUrl = str(row.get("obs_backend_url"), defaultObsUrl);
        if (obsBackendUrl.isBlank()) {
            obsBackendUrl = defaultObsUrl;
        }
        boolean autoApprove = row.get("auto_approve_low_risk") == null
                || Boolean.TRUE.equals(row.get("auto_approve_low_risk"));
        String customPrompt = str(row.get("custom_system_prompt"), "");
        String updatedAt = row.get("updated_at") == null ? null : row.get("updated_at").toString();

        String decryptedKey = "";
        String decryptError = null;
        if (!encrypted.isBlank()) {
            try {
                decryptedKey = cryptoService.decryptApiKey(encrypted);
            } catch (Exception ex) {
                decryptError = ex.getMessage();
            }
        }

        boolean hasApiKey = !encrypted.isBlank() && decryptError == null;
        boolean configured = !modelId.isBlank()
                && (hasApiKey || ("openai-compatible".equals(provider) && !baseUrl.isBlank()));

        UserAiConfigPublic publicCfg = new UserAiConfigPublic(
                provider, baseUrl, modelId, hasApiKey, apiKeyHint,
                obsBackendUrl, autoApprove, customPrompt, updatedAt
        );
        return new LoadedUserAiConfig(publicCfg, decryptedKey, configured, decryptError);
    }

    public SaveConfigResult saveUserConfig(String accessToken, String userId, Map<String, Object> body) {
        Map<String, Object> input = body == null ? Map.of() : body;

        String provider = str(input.get("provider"), "openai").toLowerCase(Locale.ROOT);
        if (!VALID_PROVIDERS.contains(provider)) {
            throw new IllegalArgumentException("provider 必须为 openai / anthropic / google / openai-compatible");
        }
        String baseUrl = str(input.get("baseUrl"), str(input.get("base_url"), ""));
        String modelId = str(input.get("modelId"), str(input.get("model_id"), ""));
        if (modelId.isBlank()) {
            throw new IllegalArgumentException("请填写模型 ID（modelId）");
        }
        if ("openai-compatible".equals(provider) && baseUrl.isBlank()) {
            throw new IllegalArgumentException(
                    "OpenAI-Compatible 提供商必须填写 Base URL（如 https://api.deepseek.com/v1 或 http://localhost:11434/v1）。"
            );
        }
        if (!baseUrl.isBlank()) {
            validateHttpUrl(baseUrl, "baseUrl");
        }

        String obsBackendUrl = str(input.get("obsBackendUrl"), str(input.get("obs_backend_url"), envLoader.getDefaultObsBackendUrl()));
        if (obsBackendUrl.isBlank()) {
            obsBackendUrl = envLoader.getDefaultObsBackendUrl();
        }
        validateHttpUrl(obsBackendUrl, "obsBackendUrl");

        boolean autoApprove = input.get("autoApproveLowRisk") != null
                ? Boolean.parseBoolean(input.get("autoApproveLowRisk").toString())
                : (input.get("auto_approve_low_risk") == null || Boolean.parseBoolean(input.get("auto_approve_low_risk").toString()));

        String customPrompt = str(input.get("customSystemPrompt"), str(input.get("custom_system_prompt"), ""));
        if (customPrompt.length() > 4000) {
            throw new IllegalArgumentException("自定义系统提示词不能超过 4000 字符");
        }

        String rawApiKey = str(input.get("apiKey"), str(input.get("api_key"), ""));
        boolean clearApiKey = Boolean.TRUE.equals(input.get("clearApiKey"))
                || "true".equalsIgnoreCase(str(input.get("clearApiKey"), ""));

        Optional<Map<String, Object>> existingOpt = supabaseClient.getUserAiConfig(accessToken, userId);
        String apiKeyEncrypted = existingOpt.map(m -> str(m.get("api_key_encrypted"), "")).orElse("");
        String apiKeyHint = existingOpt.map(m -> str(m.get("api_key_hint"), "")).orElse("");
        String encryptionWarning = null;

        if (clearApiKey) {
            apiKeyEncrypted = null;
            apiKeyHint = null;
        } else if (!rawApiKey.isBlank()) {
            CryptoService.EncryptResult enc = cryptoService.encryptApiKey(rawApiKey);
            apiKeyEncrypted = enc.ciphertext();
            apiKeyHint = CryptoService.maskApiKeyHint(rawApiKey);
            encryptionWarning = enc.warning();
        } else if (apiKeyEncrypted.isBlank()) {
            apiKeyEncrypted = null;
            apiKeyHint = null;
        }

        Map<String, Object> upsertRow = new LinkedHashMap<>();
        upsertRow.put("user_id", userId);
        upsertRow.put("provider", provider);
        upsertRow.put("base_url", baseUrl.isBlank() ? null : baseUrl);
        upsertRow.put("model_id", modelId);
        upsertRow.put("api_key_encrypted", apiKeyEncrypted);
        upsertRow.put("api_key_hint", apiKeyHint);
        upsertRow.put("obs_backend_url", obsBackendUrl);
        upsertRow.put("auto_approve_low_risk", autoApprove);
        upsertRow.put("custom_system_prompt", customPrompt.isBlank() ? null : customPrompt);

        Map<String, Object> saved = supabaseClient.upsertUserAiConfig(accessToken, upsertRow);
        boolean hasApiKey = saved.get("api_key_encrypted") != null && !saved.get("api_key_encrypted").toString().isBlank();
        String savedBaseUrl = str(saved.get("base_url"), "");
        String savedModelId = str(saved.get("model_id"), modelId);
        String savedProvider = normalizeProvider(str(saved.get("provider"), provider));
        boolean configured = !savedModelId.isBlank()
                && (hasApiKey || ("openai-compatible".equals(savedProvider) && !savedBaseUrl.isBlank()));

        UserAiConfigPublic publicCfg = new UserAiConfigPublic(
                savedProvider,
                savedBaseUrl,
                savedModelId,
                hasApiKey,
                str(saved.get("api_key_hint"), ""),
                str(saved.get("obs_backend_url"), obsBackendUrl),
                saved.get("auto_approve_low_risk") == null || Boolean.TRUE.equals(saved.get("auto_approve_low_risk")),
                str(saved.get("custom_system_prompt"), ""),
                saved.get("updated_at") == null ? null : saved.get("updated_at").toString()
        );

        return new SaveConfigResult(publicCfg, configured, encryptionWarning);
    }

    private static String normalizeProvider(String raw) {
        String lower = raw == null ? "openai" : raw.trim().toLowerCase(Locale.ROOT);
        return VALID_PROVIDERS.contains(lower) ? lower : "openai";
    }

    private static void validateHttpUrl(String rawUrl, String fieldName) {
        try {
            URI uri = URI.create(rawUrl);
            String scheme = uri.getScheme();
            if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))
                    || uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalArgumentException(fieldName + " 必须为合法的 http/https 地址");
            }
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(fieldName + " 格式无效：" + rawUrl);
        }
    }

    private static String str(Object value, String fallback) {
        return value == null ? fallback : value.toString().trim();
    }
}
