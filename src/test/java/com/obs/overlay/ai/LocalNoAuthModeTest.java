package com.obs.overlay.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.obs.overlay.ai.agent.ObsAgentOrchestrator;
import com.obs.overlay.ai.agent.ToolApprovalCoordinator;
import com.obs.overlay.ai.config.AiEnvLoader;
import com.obs.overlay.ai.config.AiProperties;
import com.obs.overlay.ai.controller.AiAssistantController;
import com.obs.overlay.ai.model.AiModels.LoadedUserAiConfig;
import com.obs.overlay.ai.model.DynamicModelProviderFactory;
import com.obs.overlay.ai.security.CryptoService;
import com.obs.overlay.ai.security.LocalAiStateStore;
import com.obs.overlay.ai.security.SupabaseRlsClient;
import com.obs.overlay.ai.security.UnauthorizedException;
import com.obs.overlay.ai.security.UserConfigService;
import com.obs.overlay.ai.skills.SkillRegistryService;
import com.obs.overlay.ai.tools.ObsControlGateway;
import com.obs.overlay.ai.tools.ObsToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class LocalNoAuthModeTest {

    private static final String TEST_SECRET =
            "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

    @Test
    @DisplayName("ai.auth-required=false 时免登录即可加密读写配置、本地预设与审计日志")
    void allowsNoAuthLocalStorageWithEncryptedApiKey(@TempDir Path tempDir) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        AiProperties props = new AiProperties();
        props.setAuthRequired(false);
        props.setConfigEncryptionSecret(TEST_SECRET);

        AiEnvLoader envLoader = new AiEnvLoader(props);
        LocalAiStateStore localStore = new LocalAiStateStore(mapper, tempDir);
        SupabaseRlsClient supabaseClient = new SupabaseRlsClient(envLoader, RestClient.builder().build(), mapper, localStore);
        CryptoService cryptoService = new CryptoService(TEST_SECRET);
        UserConfigService userConfigService = new UserConfigService(supabaseClient, cryptoService, envLoader);
        AiAssistantController controller = buildController(envLoader, supabaseClient, userConfigService, mapper);

        // 1. 公开配置明确下发 authRequired=false
        assertEquals(false, controller.publicConfig().get("authRequired"));

        // 2. 不传 Authorization 头保存模型配置，密文落盘且绝无明文 API Key
        Map<String, Object> saveRes = controller.saveConfig(null, Map.of(
                "provider", "openai-compatible",
                "baseUrl", "https://api.deepseek.com/v1",
                "modelId", "deepseek-chat",
                "apiKey", "sk-deepseek-local-secret-8888",
                "autoApproveLowRisk", true
        ));
        assertEquals(true, saveRes.get("ok"));
        assertEquals(true, saveRes.get("configured"));

        String rawConfigJson = Files.readString(tempDir.resolve("ai-local-config.json"));
        assertFalse(rawConfigJson.contains("sk-deepseek-local-secret-8888"), "本地磁盘文件绝不能包含明文 API Key");
        assertTrue(rawConfigJson.contains("v1:"), "本地磁盘文件应使用 AES-256-GCM 密文");

        LoadedUserAiConfig loaded = userConfigService.loadUserConfig(
                SupabaseRlsClient.LOCAL_NO_AUTH_TOKEN, SupabaseRlsClient.LOCAL_USER.id()
        );
        assertEquals("sk-deepseek-local-secret-8888", loaded.decryptedApiKey());

        // 3. 本地预设增查删 + 本地审计日志
        Map<String, Object> savedPreset = controller.savePreset(null, Map.of(
                "presetName", "极简本地局",
                "description", "免登录测试预设",
                "configSnapshot", Map.of("overlay", Map.of("overlayStyle", "minimal"), "cookie", "SESSDATA=leak")
        ));
        assertEquals(true, savedPreset.get("ok"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> presets = (List<Map<String, Object>>) controller.listPresets(null).get("presets");
        assertEquals(1, presets.size());
        assertEquals("极简本地局", presets.get(0).get("preset_name"));
        assertFalse(Files.readString(tempDir.resolve("ai-local-presets.json")).contains("SESSDATA=leak"));

        supabaseClient.insertAuditLogSafe(SupabaseRlsClient.LOCAL_NO_AUTH_TOKEN, Map.of(
                "user_id", SupabaseRlsClient.LOCAL_USER.id(),
                "tool_name", "overlay_update_visual",
                "risk_level", "low",
                "decision", "auto",
                "result_summary", "已切换极简模式"
        ));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> logs = (List<Map<String, Object>>) controller.getConfig(null).get("auditLogs");
        assertEquals(1, logs.size());
        assertEquals("overlay_update_visual", logs.get(0).get("tool_name"));

        controller.deletePresetByQuery(null, presets.get(0).get("id").toString());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> afterDelete = (List<Map<String, Object>>) controller.listPresets(null).get("presets");
        assertTrue(afterDelete.isEmpty());
    }

    @Test
    @DisplayName("ai.auth-required=true 时严格拦截未登录请求及伪造的 local-no-auth 令牌")
    void enforcesAuthStrictlyWhenAuthRequiredIsTrue(@TempDir Path tempDir) {
        ObjectMapper mapper = new ObjectMapper();
        AiProperties props = new AiProperties();
        props.setAuthRequired(true);

        AiEnvLoader envLoader = new AiEnvLoader(props);
        LocalAiStateStore localStore = new LocalAiStateStore(mapper, tempDir);
        SupabaseRlsClient supabaseClient = new SupabaseRlsClient(envLoader, RestClient.builder().build(), mapper, localStore);
        UserConfigService userConfigService = new UserConfigService(supabaseClient, new CryptoService(TEST_SECRET), envLoader);
        AiAssistantController controller = buildController(envLoader, supabaseClient, userConfigService, mapper);

        assertEquals(true, controller.publicConfig().get("authRequired"));
        assertThrows(UnauthorizedException.class, () -> controller.getConfig(null));
        assertThrows(UnauthorizedException.class, () -> controller.getConfig("Bearer local-no-auth"));
        assertFalse(supabaseClient.isLocalNoAuthMode(SupabaseRlsClient.LOCAL_NO_AUTH_TOKEN));
    }

    private AiAssistantController buildController(AiEnvLoader envLoader,
                                                  SupabaseRlsClient supabaseClient,
                                                  UserConfigService userConfigService,
                                                  ObjectMapper mapper) {
        DynamicModelProviderFactory modelFactory = new DynamicModelProviderFactory();
        ObsControlGateway gateway = mock(ObsControlGateway.class);
        ToolApprovalCoordinator coordinator = new ToolApprovalCoordinator(
                new ObsToolRegistry(), gateway, supabaseClient, modelFactory
        );
        SkillRegistryService skills = new SkillRegistryService(Path.of("skills"));
        ObsAgentOrchestrator orchestrator = new ObsAgentOrchestrator(
                modelFactory, new ObsToolRegistry(), coordinator, skills, mapper
        );
        return new AiAssistantController(
                envLoader, supabaseClient, userConfigService, modelFactory,
                orchestrator, coordinator, skills, gateway, 8080
        );
    }
}
