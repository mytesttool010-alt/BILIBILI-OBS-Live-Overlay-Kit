package com.obs.overlay.ai.security;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.obs.overlay.ai.config.AiEnvLoader;
import com.obs.overlay.ai.model.AiModels.SupabaseUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 基于 Spring Boot 3.4 {@link RestClient} 的 Supabase Auth 与 PostgREST 零信任客户端。
 *
 * <p>严格遵守 Postgres RLS：每次请求必须携带前端透传的用户 Bearer JWT，
 * 仅使用 {@code SUPABASE_PUBLISHABLE_KEY}，绝不使用 {@code service_role} Key。
 */
@Service
public class SupabaseRlsClient {

    private static final Logger log = LoggerFactory.getLogger(SupabaseRlsClient.class);

    /** 本地免登录模式（{@code ai.auth-required=false}）内部会话标识（绝不可在 {@code authRequired=true} 时绕过鉴权）。 */
    public static final String LOCAL_NO_AUTH_TOKEN = "local-no-auth";
    public static final SupabaseUser LOCAL_USER = new SupabaseUser("local-streamer", "本地免登录模式");

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<Map<String, Object>>> LIST_MAP_TYPE = new TypeReference<>() {};

    private final AiEnvLoader envLoader;
    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final LocalAiStateStore localStore;

    @Autowired
    public SupabaseRlsClient(AiEnvLoader envLoader, ObjectMapper objectMapper, LocalAiStateStore localStore) {
        this(envLoader, RestClient.builder().build(), objectMapper, localStore);
    }

    public SupabaseRlsClient(AiEnvLoader envLoader, RestClient restClient, ObjectMapper objectMapper) {
        this(envLoader, restClient, objectMapper, new LocalAiStateStore(objectMapper));
    }

    public SupabaseRlsClient(AiEnvLoader envLoader, RestClient restClient, ObjectMapper objectMapper, LocalAiStateStore localStore) {
        this.envLoader = envLoader;
        this.restClient = restClient;
        this.objectMapper = objectMapper;
        this.localStore = localStore;
    }

    public boolean isLocalNoAuthMode(String accessToken) {
        return localStore != null
                && !envLoader.isAuthRequired()
                && LOCAL_NO_AUTH_TOKEN.equals(accessToken);
    }

    public static String extractBearerToken(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            return null;
        }
        String trimmed = authorizationHeader.trim();
        if (trimmed.length() > 7 && trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = trimmed.substring(7).trim();
            return token.isEmpty() ? null : token;
        }
        return null;
    }

    /**
     * 校验请求头中的 Bearer JWT，调用 {@code GET /auth/v1/user} 获取当前已登录用户。
     */
    public SupabaseUser requireUser(String authorizationHeader) {
        String token = extractBearerToken(authorizationHeader);
        if (token == null) {
            throw new UnauthorizedException("缺少 Authorization: Bearer <access_token> 请求头，请先登录。");
        }
        return verifyUserToken(token);
    }

    public SupabaseUser verifyUserToken(String accessToken) {
        if (accessToken == null || accessToken.isBlank()) {
            throw new UnauthorizedException("未登录或会话已过期，请重新登录。");
        }
        String baseUrl = requireSupabaseUrl();
        String apiKey = requirePublishableKey();

        URI uri = UriComponentsBuilder.fromUriString(baseUrl + "/auth/v1/user").build().toUri();
        try {
            String raw = restClient.get()
                    .uri(uri)
                    .header("apikey", apiKey)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(String.class);

            Map<String, Object> body = readJsonMap(raw);
            String id = body.get("id") == null ? "" : body.get("id").toString().trim();
            String email = body.get("email") == null ? "" : body.get("email").toString().trim();
            if (id.isEmpty()) {
                throw new UnauthorizedException("登录凭证无效或已过期，请重新登录。");
            }
            return new SupabaseUser(id, email);
        } catch (UnauthorizedException ex) {
            throw ex;
        } catch (RestClientResponseException ex) {
            throw new UnauthorizedException("登录凭证无效或已过期，请重新登录（HTTP " + ex.getStatusCode().value() + "）。");
        } catch (Exception ex) {
            throw new IllegalStateException("连接 Supabase Auth 服务失败：" + ex.getMessage(), ex);
        }
    }

    // ==================== user_ai_configs ====================

    public Optional<Map<String, Object>> getUserAiConfig(String accessToken, String userId) {
        if (isLocalNoAuthMode(accessToken)) {
            return localStore.getConfig();
        }
        URI uri = UriComponentsBuilder.fromUriString(requireSupabaseUrl() + "/rest/v1/user_ai_configs")
                .queryParam("user_id", "eq." + userId)
                .queryParam("select", "*")
                .build()
                .encode()
                .toUri();
        List<Map<String, Object>> rows = getList(accessToken, uri);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public Map<String, Object> upsertUserAiConfig(String accessToken, Map<String, Object> row) {
        if (isLocalNoAuthMode(accessToken)) {
            return localStore.saveConfig(row);
        }
        URI uri = UriComponentsBuilder.fromUriString(requireSupabaseUrl() + "/rest/v1/user_ai_configs")
                .queryParam("on_conflict", "user_id")
                .build()
                .encode()
                .toUri();
        List<Map<String, Object>> rows = postUpsert(accessToken, uri, row);
        return rows.isEmpty() ? row : rows.get(0);
    }

    // ==================== user_obs_presets ====================

    public List<Map<String, Object>> listPresets(String accessToken, String userId) {
        if (isLocalNoAuthMode(accessToken)) {
            return localStore.listPresets();
        }
        URI uri = UriComponentsBuilder.fromUriString(requireSupabaseUrl() + "/rest/v1/user_obs_presets")
                .queryParam("user_id", "eq." + userId)
                .queryParam("select", "id,user_id,preset_name,description,config_snapshot,created_at,updated_at")
                .queryParam("order", "updated_at.desc")
                .build()
                .encode()
                .toUri();
        return getList(accessToken, uri);
    }

    public Optional<Map<String, Object>> findPresetById(String accessToken, String userId, String presetId) {
        if (isLocalNoAuthMode(accessToken)) {
            return localStore.findPresetById(presetId);
        }
        URI uri = UriComponentsBuilder.fromUriString(requireSupabaseUrl() + "/rest/v1/user_obs_presets")
                .queryParam("user_id", "eq." + userId)
                .queryParam("id", "eq." + presetId)
                .queryParam("select", "id,user_id,preset_name,description,config_snapshot,created_at,updated_at")
                .build()
                .encode()
                .toUri();
        List<Map<String, Object>> rows = getList(accessToken, uri);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public Optional<Map<String, Object>> findPresetByName(String accessToken, String userId, String presetName) {
        if (isLocalNoAuthMode(accessToken)) {
            return localStore.findPresetByName(presetName);
        }
        URI uri = UriComponentsBuilder.fromUriString(requireSupabaseUrl() + "/rest/v1/user_obs_presets")
                .queryParam("user_id", "eq." + userId)
                .queryParam("preset_name", "eq." + presetName)
                .queryParam("select", "id,user_id,preset_name,description,config_snapshot,created_at,updated_at")
                .build()
                .encode()
                .toUri();
        List<Map<String, Object>> rows = getList(accessToken, uri);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public Map<String, Object> upsertPreset(String accessToken, Map<String, Object> row) {
        if (isLocalNoAuthMode(accessToken)) {
            return localStore.upsertPreset(row);
        }
        URI uri = UriComponentsBuilder.fromUriString(requireSupabaseUrl() + "/rest/v1/user_obs_presets")
                .queryParam("on_conflict", "user_id,preset_name")
                .build()
                .encode()
                .toUri();
        List<Map<String, Object>> rows = postUpsert(accessToken, uri, row);
        return rows.isEmpty() ? row : rows.get(0);
    }

    public void deletePreset(String accessToken, String userId, String presetId) {
        if (isLocalNoAuthMode(accessToken)) {
            localStore.deletePreset(presetId);
            return;
        }
        URI uri = UriComponentsBuilder.fromUriString(requireSupabaseUrl() + "/rest/v1/user_obs_presets")
                .queryParam("id", "eq." + presetId)
                .queryParam("user_id", "eq." + userId)
                .build()
                .encode()
                .toUri();
        try {
            restClient.delete()
                    .uri(uri)
                    .header("apikey", requirePublishableKey())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientResponseException ex) {
            throw new IllegalStateException("删除云端预设失败：" + extractErrorMessage(ex), ex);
        }
    }

    // ==================== agent_audit_logs ====================

    public void insertAuditLogSafe(String accessToken, Map<String, Object> row) {
        if (isLocalNoAuthMode(accessToken)) {
            try {
                localStore.appendAuditLog(row);
            } catch (Exception ex) {
                log.warn("[LocalAiStateStore] Failed to append local audit log: {}", ex.getMessage());
            }
            return;
        }
        if (accessToken == null || accessToken.isBlank()) {
            return;
        }
        try {
            URI uri = UriComponentsBuilder.fromUriString(requireSupabaseUrl() + "/rest/v1/agent_audit_logs")
                    .build()
                    .toUri();
            restClient.post()
                    .uri(uri)
                    .header("apikey", requirePublishableKey())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .header("Prefer", "return=minimal")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(row)
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception ex) {
            log.warn("[SupabaseRls] Failed to insert agent_audit_logs (verify schema.sql): {}", ex.getMessage());
        }
    }

    public List<Map<String, Object>> listRecentAuditLogsSafe(String accessToken, String userId, int limit) {
        if (isLocalNoAuthMode(accessToken)) {
            return localStore.listRecentAuditLogs(limit);
        }
        if (accessToken == null || accessToken.isBlank()) {
            return List.of();
        }
        try {
            URI uri = UriComponentsBuilder.fromUriString(requireSupabaseUrl() + "/rest/v1/agent_audit_logs")
                    .queryParam("user_id", "eq." + userId)
                    .queryParam("select", "id,thread_id,tool_name,tool_args,risk_level,decision,result_summary,created_at")
                    .queryParam("order", "created_at.desc")
                    .queryParam("limit", Math.max(1, Math.min(limit, 50)))
                    .build()
                    .encode()
                    .toUri();
            return getList(accessToken, uri);
        } catch (Exception ex) {
            log.warn("[SupabaseRls] Failed to list agent_audit_logs: {}", ex.getMessage());
            return List.of();
        }
    }

    public String getSupabaseUrl() {
        return envLoader.getSupabaseUrl();
    }

    public String getSupabasePublishableKey() {
        return envLoader.getSupabasePublishableKey();
    }

    // ==================== Internal Helpers ====================

    private List<Map<String, Object>> getList(String accessToken, URI uri) {
        try {
            String raw = restClient.get()
                    .uri(uri)
                    .header("apikey", requirePublishableKey())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(String.class);
            return readJsonList(raw);
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().value() == 401) {
                throw new UnauthorizedException("登录凭证已过期，请重新登录。");
            }
            throw new IllegalStateException("Supabase 查询失败：" + extractErrorMessage(ex), ex);
        }
    }

    private List<Map<String, Object>> postUpsert(String accessToken, URI uri, Map<String, Object> body) {
        try {
            String raw = restClient.post()
                    .uri(uri)
                    .header("apikey", requirePublishableKey())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .header("Prefer", "resolution=merge-duplicates,return=representation")
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);
            return readJsonList(raw);
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().value() == 401) {
                throw new UnauthorizedException("登录凭证已过期，请重新登录。");
            }
            throw new IllegalStateException("Supabase 保存失败：" + extractErrorMessage(ex), ex);
        }
    }

    private String requireSupabaseUrl() {
        String url = envLoader.getSupabaseUrl();
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("缺少 SUPABASE_URL / NEXT_PUBLIC_SUPABASE_URL 配置。");
        }
        return url.replaceAll("/+$", "");
    }

    private String requirePublishableKey() {
        String key = envLoader.getSupabasePublishableKey();
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("缺少 SUPABASE_PUBLISHABLE_KEY / NEXT_PUBLIC_SUPABASE_PUBLISHABLE_KEY 配置。");
        }
        return key;
    }

    private Map<String, Object> readJsonMap(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(raw, MAP_TYPE);
        } catch (Exception ex) {
            throw new IllegalStateException("解析 Supabase JSON 响应失败", ex);
        }
    }

    private List<Map<String, Object>> readJsonList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(raw, LIST_MAP_TYPE);
        } catch (Exception ex) {
            throw new IllegalStateException("解析 Supabase JSON 列表响应失败", ex);
        }
    }

    private String extractErrorMessage(RestClientResponseException ex) {
        String body = ex.getResponseBodyAsString();
        if (body != null && !body.isBlank()) {
            try {
                Map<String, Object> map = objectMapper.readValue(body, MAP_TYPE);
                if (map.get("message") != null) {
                    return map.get("message").toString();
                }
                if (map.get("error_description") != null) {
                    return map.get("error_description").toString();
                }
                if (map.get("error") != null) {
                    return map.get("error").toString();
                }
            } catch (Exception ignored) {
                // fall through
            }
            return body;
        }
        return "HTTP " + ex.getStatusCode().value();
    }
}
