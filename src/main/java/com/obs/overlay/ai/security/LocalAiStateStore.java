package com.obs.overlay.ai.security;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 本地免登录模式（{@code ai.auth-required=false}）持久化存储，将个人配置（API Key 仍经 AES-256-GCM 加密）、
 * 场景预设与审计日志以 JSON 文件形式保存在本地 {@code data/} 目录，无需依赖 Supabase 账号登录。
 */
@Component
public class LocalAiStateStore {

    private static final Logger log = LoggerFactory.getLogger(LocalAiStateStore.class);
    private static final int MAX_AUDIT_LOGS = 200;

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<Map<String, Object>>> LIST_MAP_TYPE = new TypeReference<>() {};

    private final ObjectMapper objectMapper;
    private final Path configFile;
    private final Path presetsFile;
    private final Path auditLogsFile;
    private final Object lock = new Object();

    @Autowired
    public LocalAiStateStore(ObjectMapper objectMapper) {
        this(objectMapper, Path.of("data"));
    }

    public LocalAiStateStore(ObjectMapper objectMapper, Path baseDir) {
        this.objectMapper = objectMapper;
        Path dir = (baseDir == null ? Path.of("data") : baseDir).toAbsolutePath().normalize();
        this.configFile = dir.resolve("ai-local-config.json");
        this.presetsFile = dir.resolve("ai-local-presets.json");
        this.auditLogsFile = dir.resolve("ai-local-audit-logs.json");
    }

    // ==================== user_ai_configs ====================

    public Optional<Map<String, Object>> getConfig() {
        synchronized (lock) {
            if (!Files.isRegularFile(configFile)) {
                return Optional.empty();
            }
            try {
                Map<String, Object> data = objectMapper.readValue(configFile.toFile(), MAP_TYPE);
                return (data == null || data.isEmpty()) ? Optional.empty() : Optional.of(new LinkedHashMap<>(data));
            } catch (IOException ex) {
                log.warn("[LocalAiStateStore] Failed to read {}: {}", configFile, ex.getMessage());
                return Optional.empty();
            }
        }
    }

    public Map<String, Object> saveConfig(Map<String, Object> row) {
        synchronized (lock) {
            Map<String, Object> saved = new LinkedHashMap<>();
            if (row != null) {
                saved.putAll(row);
            }
            saved.put("updated_at", Instant.now().toString());
            writeJson(configFile, saved);
            return saved;
        }
    }

    // ==================== user_obs_presets ====================

    public List<Map<String, Object>> listPresets() {
        synchronized (lock) {
            List<Map<String, Object>> presets = readPresetsLocked();
            presets.sort(Comparator.comparing(
                    (Map<String, Object> m) -> str(m.get("updated_at")),
                    Comparator.reverseOrder()
            ));
            return presets;
        }
    }

    public Optional<Map<String, Object>> findPresetById(String presetId) {
        if (presetId == null || presetId.isBlank()) {
            return Optional.empty();
        }
        synchronized (lock) {
            return readPresetsLocked().stream()
                    .filter(p -> presetId.equals(str(p.get("id"))))
                    .findFirst();
        }
    }

    public Optional<Map<String, Object>> findPresetByName(String presetName) {
        if (presetName == null || presetName.isBlank()) {
            return Optional.empty();
        }
        synchronized (lock) {
            return readPresetsLocked().stream()
                    .filter(p -> presetName.equals(str(p.get("preset_name"))))
                    .findFirst();
        }
    }

    public Map<String, Object> upsertPreset(Map<String, Object> row) {
        synchronized (lock) {
            List<Map<String, Object>> presets = readPresetsLocked();
            String targetName = str(row.get("preset_name"));
            String now = Instant.now().toString();

            Map<String, Object> saved = new LinkedHashMap<>();
            int existingIdx = -1;
            for (int i = 0; i < presets.size(); i++) {
                if (targetName.equals(str(presets.get(i).get("preset_name")))) {
                    existingIdx = i;
                    break;
                }
            }

            if (existingIdx >= 0) {
                Map<String, Object> existing = presets.get(existingIdx);
                saved.putAll(existing);
                saved.putAll(row);
                saved.put("id", str(existing.get("id")).isEmpty() ? UUID.randomUUID().toString() : existing.get("id"));
                saved.put("created_at", str(existing.get("created_at")).isEmpty() ? now : existing.get("created_at"));
                saved.put("updated_at", now);
                presets.set(existingIdx, saved);
            } else {
                saved.put("id", UUID.randomUUID().toString());
                saved.putAll(row);
                saved.put("created_at", now);
                saved.put("updated_at", now);
                presets.add(saved);
            }

            writeJson(presetsFile, presets);
            return saved;
        }
    }

    public void deletePreset(String presetId) {
        if (presetId == null || presetId.isBlank()) {
            return;
        }
        synchronized (lock) {
            List<Map<String, Object>> presets = readPresetsLocked();
            presets.removeIf(p -> presetId.equals(str(p.get("id"))));
            writeJson(presetsFile, presets);
        }
    }

    // ==================== agent_audit_logs ====================

    public void appendAuditLog(Map<String, Object> row) {
        synchronized (lock) {
            List<Map<String, Object>> logs = readAuditLogsLocked();
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", UUID.randomUUID().toString());
            if (row != null) {
                entry.putAll(row);
            }
            entry.putIfAbsent("created_at", Instant.now().toString());
            logs.add(0, entry);
            if (logs.size() > MAX_AUDIT_LOGS) {
                logs = new ArrayList<>(logs.subList(0, MAX_AUDIT_LOGS));
            }
            writeJson(auditLogsFile, logs);
        }
    }

    public List<Map<String, Object>> listRecentAuditLogs(int limit) {
        synchronized (lock) {
            List<Map<String, Object>> logs = readAuditLogsLocked();
            int safeLimit = Math.max(1, Math.min(limit, 50));
            return new ArrayList<>(logs.subList(0, Math.min(safeLimit, logs.size())));
        }
    }

    // ==================== Internal Helpers ====================

    private List<Map<String, Object>> readPresetsLocked() {
        return readListLocked(presetsFile);
    }

    private List<Map<String, Object>> readAuditLogsLocked() {
        return readListLocked(auditLogsFile);
    }

    private List<Map<String, Object>> readListLocked(Path file) {
        if (!Files.isRegularFile(file)) {
            return new ArrayList<>();
        }
        try {
            List<Map<String, Object>> raw = objectMapper.readValue(file.toFile(), LIST_MAP_TYPE);
            return raw == null ? new ArrayList<>() : new ArrayList<>(raw);
        } catch (IOException ex) {
            log.warn("[LocalAiStateStore] Failed to read {}: {}", file, ex.getMessage());
            return new ArrayList<>();
        }
    }

    private void writeJson(Path file, Object data) {
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), data);
        } catch (IOException ex) {
            throw new IllegalStateException("写入本地 AI 数据文件失败：" + file.getFileName(), ex);
        }
    }

    private static String str(Object value) {
        return value == null ? "" : value.toString().trim();
    }
}
