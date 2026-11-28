package com.obs.overlay.ai.controller;

import com.obs.overlay.ai.agent.ObsAgentOrchestrator;
import com.obs.overlay.ai.agent.ToolApprovalCoordinator;
import com.obs.overlay.ai.config.AiEnvLoader;
import com.obs.overlay.ai.model.AiModels.ChatTurnMessage;
import com.obs.overlay.ai.model.AiModels.ConnectivityTestResult;
import com.obs.overlay.ai.model.AiModels.LoadedUserAiConfig;
import com.obs.overlay.ai.model.AiModels.PendingApprovalPayload;
import com.obs.overlay.ai.model.AiModels.SkillDefinition;
import com.obs.overlay.ai.model.AiModels.SupabaseUser;
import com.obs.overlay.ai.model.AiModels.UserModelConfigInput;
import com.obs.overlay.ai.model.DynamicModelProviderFactory;
import com.obs.overlay.ai.security.SupabaseRlsClient;
import com.obs.overlay.ai.security.UnauthorizedException;
import com.obs.overlay.ai.security.UserConfigService;
import com.obs.overlay.ai.skills.SkillRegistryService;
import com.obs.overlay.ai.tools.ObsControlGateway;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 纯 Java AI 副驾驶全功能 REST 与 SSE 流式对话控制器。
 *
 * <p>同时映射 {@code /api/ai/**} 与兼容 3001 独立端口的 {@code /api/chat}、{@code /api/config}、
 * {@code /api/presets}、{@code /api/skills}、{@code /api/obs/health} 路由，确保 8080 内置与 3001 单挂双模式无缝互通。
 */
@RestController
public class AiAssistantController {

    private static final Logger log = LoggerFactory.getLogger(AiAssistantController.class);
    private static final long SSE_TIMEOUT_MILLIS = 180_000L;

    private final AiEnvLoader envLoader;
    private final SupabaseRlsClient supabaseClient;
    private final UserConfigService userConfigService;
    private final DynamicModelProviderFactory modelProviderFactory;
    private final ObsAgentOrchestrator agentOrchestrator;
    private final ToolApprovalCoordinator approvalCoordinator;
    private final SkillRegistryService skillRegistryService;
    private final ObsControlGateway obsControlGateway;
    private final int primaryPort;

    private final ExecutorService chatExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "obs-ai-chat-worker");
        t.setDaemon(true);
        return t;
    });

    public AiAssistantController(AiEnvLoader envLoader,
                                 SupabaseRlsClient supabaseClient,
                                 UserConfigService userConfigService,
                                 DynamicModelProviderFactory modelProviderFactory,
                                 ObsAgentOrchestrator agentOrchestrator,
                                 ToolApprovalCoordinator approvalCoordinator,
                                 SkillRegistryService skillRegistryService,
                                 ObsControlGateway obsControlGateway,
                                 @Value("${server.port:8080}") int primaryPort) {
        this.envLoader = envLoader;
        this.supabaseClient = supabaseClient;
        this.userConfigService = userConfigService;
        this.modelProviderFactory = modelProviderFactory;
        this.agentOrchestrator = agentOrchestrator;
        this.approvalCoordinator = approvalCoordinator;
        this.skillRegistryService = skillRegistryService;
        this.obsControlGateway = obsControlGateway;
        this.primaryPort = primaryPort;
    }

    @PreDestroy
    public void shutdown() {
        chatExecutor.shutdownNow();
    }

    // ==================== 1. 公开前端初始化配置（不含任何服务端私密密钥） ====================

    @GetMapping({"/api/ai/public-config", "/api/public-config"})
    public Map<String, Object> publicConfig() {
        String supabaseUrl = envLoader.getSupabaseUrl();
        String publishableKey = envLoader.getSupabasePublishableKey();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("supabaseUrl", supabaseUrl);
        res.put("supabasePublishableKey", publishableKey);
        res.put("supabaseConfigured", !supabaseUrl.isBlank() && !publishableKey.isBlank());
        res.put("authRequired", envLoader.isAuthRequired());
        res.put("primaryPort", primaryPort);
        res.put("standalonePort", envLoader.getStandalonePort());
        res.put("defaultObsBackendUrl", envLoader.getDefaultObsBackendUrl());
        return res;
    }

    // ==================== 2. OBS 健康检查与状态摘要 ====================

    @GetMapping({"/api/ai/health", "/api/obs/health"})
    public Map<String, Object> obsHealth(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(value = "obsUrl", required = false) String obsUrlParam) {

        String obsUrl = resolveObsUrlBestEffort(authorization, obsUrlParam);
        long startedAt = System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("obsBackendUrl", obsUrl);
        out.put("checkedAt", Instant.now().toString());
        try {
            Map<String, Object> all = obsControlGateway.getAllStatus(obsUrl);
            long latencyMs = System.currentTimeMillis() - startedAt;
            Map<String, Object> overlay = asMap(all.get("overlay"));
            Map<String, Object> visual = asMap(overlay.get("visualConfig"));
            out.put("online", true);
            out.put("latencyMs", latencyMs);
            out.put("connectedClients", overlay.getOrDefault("connectedClients", 0));
            out.put("overlayStyle", visual.getOrDefault("overlayStyle", "default"));
            out.put("modules", all);
            return out;
        } catch (Exception ex) {
            out.put("online", false);
            out.put("latencyMs", System.currentTimeMillis() - startedAt);
            out.put("error", ex.getMessage());
            return out;
        }
    }

    // ==================== 3. 动态 Skills 查询与热重载 ====================

    @GetMapping({"/api/ai/skills", "/api/skills"})
    public Map<String, Object> listSkills() {
        List<SkillDefinition> skills = skillRegistryService.getAll();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("skills", skills);
        out.put("meta", skillRegistryService.getMetadata());
        return out;
    }

    @PostMapping({"/api/ai/skills/rescan", "/api/skills/rescan"})
    public Map<String, Object> rescanSkills() {
        List<SkillDefinition> skills = skillRegistryService.rescan();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("skills", skills);
        out.put("meta", skillRegistryService.getMetadata());
        return out;
    }

    // ==================== 4. 个人模型配置与连通性探测 ====================

    @GetMapping({"/api/ai/config", "/api/config"})
    public Map<String, Object> getConfig(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        AuthContext auth = authenticate(authorization);
        LoadedUserAiConfig loaded = userConfigService.loadUserConfig(auth.token(), auth.user().id());
        List<Map<String, Object>> auditLogs = supabaseClient.listRecentAuditLogsSafe(auth.token(), auth.user().id(), 20);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user", Map.of("id", auth.user().id(), "email", auth.user().email()));
        out.put("config", loaded.publicConfig());
        out.put("configured", loaded.configured());
        if (loaded.decryptError() != null) {
            out.put("decryptWarning", loaded.decryptError());
        }
        out.put("auditLogs", auditLogs);
        return out;
    }

    @RequestMapping(value = {"/api/ai/config", "/api/config"}, method = {RequestMethod.PUT, RequestMethod.POST})
    public Map<String, Object> saveConfig(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthContext auth = authenticate(authorization);
        UserConfigService.SaveConfigResult saved = userConfigService.saveUserConfig(auth.token(), auth.user().id(), body);
        List<Map<String, Object>> auditLogs = supabaseClient.listRecentAuditLogsSafe(auth.token(), auth.user().id(), 20);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("config", saved.publicConfig());
        out.put("configured", saved.configured());
        if (saved.encryptionWarning() != null) {
            out.put("encryptionWarning", saved.encryptionWarning());
        }
        out.put("auditLogs", auditLogs);
        return out;
    }

    @PostMapping({"/api/ai/config/test", "/api/config/test"})
    public ConnectivityTestResult testModelConnectivity(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthContext auth = authenticate(authorization);
        LoadedUserAiConfig stored = userConfigService.loadUserConfig(auth.token(), auth.user().id());
        Map<String, Object> input = body == null ? Map.of() : body;

        String provider = firstNonBlank(strOrNull(input.get("provider")), stored.publicConfig().provider(), "openai");
        String baseUrl = input.containsKey("baseUrl") || input.containsKey("base_url")
                ? strOrEmpty(input.containsKey("baseUrl") ? input.get("baseUrl") : input.get("base_url"))
                : stored.publicConfig().baseUrl();
        String modelId = firstNonBlank(
                strOrNull(input.get("modelId")),
                strOrNull(input.get("model_id")),
                stored.publicConfig().modelId()
        );
        String rawApiKey = firstNonBlank(
                strOrNull(input.get("apiKey")),
                strOrNull(input.get("api_key")),
                stored.decryptedApiKey()
        );

        return modelProviderFactory.testConnectivity(new UserModelConfigInput(provider, baseUrl, modelId, rawApiKey));
    }

    // ==================== 5. Supabase 云端场景预设管理 ====================

    @GetMapping({"/api/ai/presets", "/api/presets"})
    public Map<String, Object> listPresets(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        AuthContext auth = authenticate(authorization);
        List<Map<String, Object>> presets = supabaseClient.listPresets(auth.token(), auth.user().id());
        return Map.of("presets", presets);
    }

    @PostMapping({"/api/ai/presets", "/api/presets"})
    public Map<String, Object> savePreset(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthContext auth = authenticate(authorization);
        Map<String, Object> payload = body == null ? Map.of() : body;

        String presetName = firstNonBlank(
                strOrNull(payload.get("presetName")),
                strOrNull(payload.get("preset_name")),
                strOrNull(payload.get("name"))
        );
        if (presetName.isBlank() || presetName.length() > 80) {
            throw new IllegalArgumentException("presetName 不能为空且不能超过 80 字符");
        }
        String description = strOrEmpty(payload.get("description"));
        if (description.length() > 300) {
            throw new IllegalArgumentException("description 不能超过 300 字符");
        }

        LoadedUserAiConfig userCfg = userConfigService.loadUserConfig(auth.token(), auth.user().id());
        String obsUrl = firstNonBlank(strOrNull(payload.get("obsBackendUrl")), userCfg.publicConfig().obsBackendUrl(), envLoader.getDefaultObsBackendUrl());

        Object rawSnapshot = payload.get("configSnapshot") != null
                ? payload.get("configSnapshot")
                : payload.get("config_snapshot");
        Object snapshot = (rawSnapshot instanceof Map<?, ?> m && !m.isEmpty())
                ? ObsControlGateway.sanitizeSensitiveData(m)
                : obsControlGateway.captureSanitizedSnapshot(obsUrl);

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("user_id", auth.user().id());
        row.put("preset_name", presetName);
        row.put("description", description);
        row.put("config_snapshot", snapshot);

        Map<String, Object> saved = supabaseClient.upsertPreset(auth.token(), row);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("preset", saved);
        return out;
    }

    @DeleteMapping({"/api/ai/presets", "/api/presets"})
    public Map<String, Object> deletePresetByQuery(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam("id") String id) {
        AuthContext auth = authenticate(authorization);
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("缺少预设 id");
        }
        supabaseClient.deletePreset(auth.token(), auth.user().id(), id.trim());
        return Map.of("ok", true, "deletedId", id.trim());
    }

    @DeleteMapping({"/api/ai/presets/{id}", "/api/presets/{id}"})
    public Map<String, Object> deletePresetByPath(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("id") String id) {
        return deletePresetByQuery(authorization, id);
    }

    @PostMapping({"/api/ai/presets/apply", "/api/presets/apply"})
    @SuppressWarnings("unchecked")
    public Map<String, Object> applyPreset(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthContext auth = authenticate(authorization);
        Map<String, Object> payload = body == null ? Map.of() : body;

        String presetId = firstNonBlank(strOrNull(payload.get("presetId")), strOrNull(payload.get("id")));
        String presetName = firstNonBlank(strOrNull(payload.get("presetName")), strOrNull(payload.get("preset_name")));
        if (presetId.isBlank() && presetName.isBlank()) {
            throw new IllegalArgumentException("必须提供 presetId 或 presetName");
        }

        Optional<Map<String, Object>> found = !presetId.isBlank()
                ? supabaseClient.findPresetById(auth.token(), auth.user().id(), presetId)
                : supabaseClient.findPresetByName(auth.token(), auth.user().id(), presetName);

        Map<String, Object> preset = found.orElseThrow(() ->
                new IllegalArgumentException("未找到指定的云端预设"));

        LoadedUserAiConfig userCfg = userConfigService.loadUserConfig(auth.token(), auth.user().id());
        String obsUrl = firstNonBlank(strOrNull(payload.get("obsBackendUrl")), userCfg.publicConfig().obsBackendUrl(), envLoader.getDefaultObsBackendUrl());

        Map<String, Object> snapshot = preset.get("config_snapshot") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : Map.of();
        Map<String, Object> applied = obsControlGateway.applySnapshot(obsUrl, snapshot);

        Map<String, Object> auditRow = new LinkedHashMap<>();
        auditRow.put("user_id", auth.user().id());
        auditRow.put("thread_id", "preset-drawer-" + UUID.randomUUID().toString().substring(0, 8));
        auditRow.put("tool_name", "preset_apply");
        auditRow.put("tool_args", Map.of(
                "presetId", String.valueOf(preset.getOrDefault("id", "")),
                "presetName", String.valueOf(preset.getOrDefault("preset_name", ""))
        ));
        auditRow.put("risk_level", "high");
        auditRow.put("decision", "approved");
        auditRow.put("result_summary", "从预设抽屉一键应用云端预设「" + preset.get("preset_name") + "」，生效模块：" + applied.get("appliedSections"));
        supabaseClient.insertAuditLogSafe(auth.token(), auditRow);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("presetId", preset.get("id"));
        out.put("presetName", preset.get("preset_name"));
        out.putAll(applied);
        return out;
    }

    // ==================== 6. SSE 流式智能体对话与高风险审批恢复 ====================

    @PostMapping({"/api/ai/chat", "/api/chat"})
    public ResponseEntity<SseEmitter> streamChat(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody(required = false) Map<String, Object> body) {

        AuthContext auth = authenticate(authorization);
        LoadedUserAiConfig loaded = userConfigService.loadUserConfig(auth.token(), auth.user().id());
        if (!loaded.configured()) {
            throw new AiConfigRequiredException(loaded.decryptError() != null
                    ? "无法解密已保存的 API Key，请重新打开「⚙ 模型设置」填写并保存：" + loaded.decryptError()
                    : "请先点击右上角「⚙ 模型设置」配置模型提供商、Model ID 与 API Key。");
        }

        Map<String, Object> payload = body == null ? Map.of() : body;
        ParsedChatInput parsed = parseChatInput(payload);
        String threadId = firstNonBlank(strOrNull(payload.get("threadId")), UUID.randomUUID().toString());
        List<String> enabledSkillIds = toOptionalStringList(payload.get("enabledSkillIds"));
        List<String> disabledSkillIds = toOptionalStringList(payload.get("disabledSkillIds"));

        UserModelConfigInput modelConfig = new UserModelConfigInput(
                loaded.publicConfig().provider(),
                loaded.publicConfig().baseUrl(),
                loaded.publicConfig().modelId(),
                loaded.decryptedApiKey()
        );

        ObsAgentOrchestrator.ChatRunRequest runRequest = new ObsAgentOrchestrator.ChatRunRequest(
                threadId,
                auth.user().id(),
                auth.token(),
                loaded.publicConfig().obsBackendUrl(),
                loaded.publicConfig().autoApproveLowRisk(),
                loaded.publicConfig().customSystemPrompt(),
                modelConfig,
                parsed.userMessage(),
                parsed.history(),
                enabledSkillIds,
                disabledSkillIds
        );

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MILLIS);
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onCompletion(() -> closed.set(true));
        emitter.onTimeout(() -> {
            if (closed.compareAndSet(false, true)) {
                try {
                    emitter.send(SseEmitter.event().name("error").data(Map.of("message", "流式对话响应超时，请重试。")));
                    emitter.complete();
                } catch (Exception ignored) {
                    // ignore broken pipe
                }
            }
        });
        emitter.onError(ex -> closed.set(true));

        chatExecutor.submit(() -> {
            ObsAgentOrchestrator.AgentEventListener listener = new ObsAgentOrchestrator.AgentEventListener() {
                @Override
                public void onTextDelta(String delta) {
                    sendSse(emitter, closed, "text-delta", Map.of("delta", delta));
                }

                @Override
                public void onToolStart(String toolCallId, String toolName, String riskLevel,
                                        String argsSummary, Map<String, Object> auditArgs) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("toolCallId", toolCallId);
                    data.put("toolName", toolName);
                    data.put("riskLevel", riskLevel);
                    data.put("argsSummary", argsSummary);
                    data.put("auditArgs", auditArgs == null ? Map.of() : auditArgs);
                    sendSse(emitter, closed, "tool-start", data);
                }

                @Override
                public void onToolResult(String toolCallId, String toolName, boolean ok,
                                         String riskLevel, String summary, Object resultData) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("toolCallId", toolCallId);
                    data.put("toolName", toolName);
                    data.put("ok", ok);
                    data.put("riskLevel", riskLevel);
                    data.put("summary", summary);
                    data.put("data", resultData);
                    sendSse(emitter, closed, "tool-result", data);
                }

                @Override
                public void onApprovalRequired(PendingApprovalPayload approval) {
                    sendSse(emitter, closed, "approval-required", approval);
                }

                @Override
                public void onError(String message) {
                    sendSse(emitter, closed, "error", Map.of("message", message == null ? "未知错误" : message));
                }

                @Override
                public void onDone(String tid, boolean awaitingApproval, PendingApprovalPayload pendingApproval) {
                    Map<String, Object> donePayload = new LinkedHashMap<>();
                    donePayload.put("threadId", tid);
                    donePayload.put("awaitingApproval", awaitingApproval);
                    donePayload.put("pendingApproval", pendingApproval);
                    sendSse(emitter, closed, "done", donePayload);
                    if (closed.compareAndSet(false, true)) {
                        try {
                            emitter.complete();
                        } catch (Exception ignored) {
                            // ignore
                        }
                    }
                }
            };

            try {
                agentOrchestrator.runChatTurn(runRequest, listener);
            } catch (Exception ex) {
                log.warn("[AiController] Unexpected SSE worker failure: {}", ex.getMessage());
                listener.onError(ex.getMessage());
                listener.onDone(threadId, false, null);
            }
        });

        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform")
                .header("X-Accel-Buffering", "no")
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(emitter);
    }

    @PostMapping({"/api/ai/chat/approve", "/api/chat/approve"})
    public ToolApprovalCoordinator.ApprovalResolutionResult resolveApproval(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthContext auth = authenticate(authorization);
        Map<String, Object> payload = body == null ? Map.of() : body;

        String threadId = strOrNull(payload.get("threadId"));
        if (threadId == null || threadId.isBlank()) {
            throw new IllegalArgumentException("缺少 threadId 参数");
        }
        Object rawApproved = payload.get("approved");
        if (rawApproved == null) {
            throw new IllegalArgumentException("缺少 approved 布尔参数");
        }
        boolean approved = rawApproved instanceof Boolean b
                ? b
                : Boolean.parseBoolean(rawApproved.toString().trim());
        String note = strOrEmpty(payload.get("note"));

        // 实时加载最新用户配置：支持在待审批间隙切换模型后依然用新模型生成总结
        UserModelConfigInput latestModelConfig = null;
        try {
            LoadedUserAiConfig loaded = userConfigService.loadUserConfig(auth.token(), auth.user().id());
            if (loaded.configured()) {
                latestModelConfig = new UserModelConfigInput(
                        loaded.publicConfig().provider(),
                        loaded.publicConfig().baseUrl(),
                        loaded.publicConfig().modelId(),
                        loaded.decryptedApiKey()
                );
            }
        } catch (Exception ignored) {
            // 回退到挂起时保存的模型配置
        }

        return approvalCoordinator.resolveApproval(threadId, auth.user().id(), auth.token(), approved, note, latestModelConfig);
    }

    // ==================== 统一异常处理 ====================

    @ExceptionHandler(AiConfigRequiredException.class)
    public ResponseEntity<Map<String, Object>> handleAiConfigRequired(AiConfigRequiredException ex) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", "AI_CONFIG_REQUIRED");
        err.put("error", ex.getMessage());
        return ResponseEntity.badRequest()
                .contentType(MediaType.APPLICATION_JSON)
                .body(err);
    }

    @ExceptionHandler(UnauthorizedException.class)
    public ResponseEntity<Map<String, Object>> handleUnauthorized(UnauthorizedException ex) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", ex.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", ex.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> handleInternalError(IllegalStateException ex) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", ex.getMessage()));
    }

    // ==================== Private Helpers ====================

    private static final class AiConfigRequiredException extends RuntimeException {
        private AiConfigRequiredException(String message) {
            super(message);
        }
    }

    private record AuthContext(String token, SupabaseUser user) {
    }

    private record ParsedChatInput(String userMessage, List<ChatTurnMessage> history) {
    }

    private AuthContext authenticate(String authorizationHeader) {
        String token = SupabaseRlsClient.extractBearerToken(authorizationHeader);
        if (token != null && !SupabaseRlsClient.LOCAL_NO_AUTH_TOKEN.equals(token)) {
            SupabaseUser user = supabaseClient.verifyUserToken(token);
            return new AuthContext(token, user);
        }
        if (!envLoader.isAuthRequired()) {
            return new AuthContext(SupabaseRlsClient.LOCAL_NO_AUTH_TOKEN, SupabaseRlsClient.LOCAL_USER);
        }
        throw new UnauthorizedException("缺少 Authorization: Bearer <access_token> 请求头，请先登录。");
    }

    private String resolveObsUrlBestEffort(String authorization, String obsUrlParam) {
        if (obsUrlParam != null && !obsUrlParam.isBlank()) {
            return obsUrlParam.trim().replaceAll("/+$", "");
        }
        try {
            AuthContext auth = authenticate(authorization);
            LoadedUserAiConfig cfg = userConfigService.loadUserConfig(auth.token(), auth.user().id());
            if (!cfg.publicConfig().obsBackendUrl().isBlank()) {
                return cfg.publicConfig().obsBackendUrl();
            }
        } catch (Exception ignored) {
            // 未登录或 token 过期时回退默认本机地址
        }
        return envLoader.getDefaultObsBackendUrl();
    }

    private ParsedChatInput parseChatInput(Map<String, Object> payload) {
        String directMessage = strOrNull(payload.get("message"));
        List<ChatTurnMessage> parsedMessages = parseMessageList(payload.get("messages"));

        if (!parsedMessages.isEmpty()) {
            int lastUserIdx = -1;
            for (int i = parsedMessages.size() - 1; i >= 0; i--) {
                if ("user".equalsIgnoreCase(parsedMessages.get(i).role())) {
                    lastUserIdx = i;
                    break;
                }
            }
            if (lastUserIdx >= 0) {
                String latestUserText = parsedMessages.get(lastUserIdx).content();
                List<ChatTurnMessage> history = new ArrayList<>(parsedMessages.subList(0, lastUserIdx));
                return new ParsedChatInput(latestUserText, history);
            }
        }

        if (directMessage != null && !directMessage.isBlank()) {
            List<ChatTurnMessage> history = parseMessageList(payload.get("history"));
            return new ParsedChatInput(directMessage, history);
        }

        throw new IllegalArgumentException("对话消息不能为空（请提供非空的 messages 或 message）。");
    }

    private List<ChatTurnMessage> parseMessageList(Object raw) {
        if (!(raw instanceof Collection<?> col)) {
            return List.of();
        }
        List<ChatTurnMessage> list = new ArrayList<>();
        for (Object item : col) {
            if (item instanceof Map<?, ?> m) {
                String role = strOrNull(m.get("role"));
                String content = strOrNull(m.get("content"));
                if (role != null && content != null) {
                    list.add(new ChatTurnMessage(role, content));
                }
            }
        }
        return list;
    }

    private static void sendSse(SseEmitter emitter, AtomicBoolean closed, String eventName, Object data) {
        if (closed.get()) {
            return;
        }
        synchronized (emitter) {
            if (closed.get()) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().name(eventName).data(data, MediaType.APPLICATION_JSON));
            } catch (Exception ex) {
                closed.set(true);
            }
        }
    }

    private static List<String> toOptionalStringList(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Collection<?> col)) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (Object item : col) {
            if (item != null) {
                String s = item.toString().trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        return obj instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static String strOrNull(Object value) {
        if (value == null) return null;
        String s = value.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static String strOrEmpty(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return "";
    }
}
