package com.obs.overlay.ai.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统一解析 AI 助手运行所需的 Supabase 与加密配置。
 *
 * <p>优先级：JVM System Property &gt; 操作系统环境变量 &gt; 根目录 {@code .env.local}/{@code .env} &gt;
 * 兼容旧目录 {@code ai-assistant/.env.local} &gt; {@code application.yml} 默认值。
 */
@Component
public class AiEnvLoader {

    private static final Logger log = LoggerFactory.getLogger(AiEnvLoader.class);

    private final AiProperties properties;
    private final Map<String, String> dotEnvValues;

    @Autowired
    public AiEnvLoader(AiProperties properties) {
        this(properties, List.of(
                Path.of(".env.local"),
                Path.of(".env"),
                Path.of("ai-assistant", ".env.local"),
                Path.of("ai-assistant", ".env")
        ));
    }

    AiEnvLoader(AiProperties properties, List<Path> envCandidatePaths) {
        this.properties = properties == null ? new AiProperties() : properties;
        this.dotEnvValues = loadDotEnvFiles(envCandidatePaths);
    }

    public String getSupabaseUrl() {
        return firstNonBlank(
                readEnv("SUPABASE_URL"),
                readEnv("NEXT_PUBLIC_SUPABASE_URL"),
                properties.getSupabaseUrl()
        );
    }

    public String getSupabasePublishableKey() {
        return firstNonBlank(
                readEnv("SUPABASE_PUBLISHABLE_KEY"),
                readEnv("NEXT_PUBLIC_SUPABASE_PUBLISHABLE_KEY"),
                properties.getSupabasePublishableKey()
        );
    }

    public String getConfigEncryptionSecret() {
        return firstNonBlank(
                readEnv("CONFIG_ENCRYPTION_SECRET"),
                properties.getConfigEncryptionSecret()
        );
    }

    public String getDefaultObsBackendUrl() {
        String resolved = firstNonBlank(
                readEnv("OBS_BACKEND_URL"),
                properties.getDefaultObsBackendUrl(),
                "http://localhost:8080"
        );
        return resolved.replaceAll("/+$", "");
    }

    public int getStandalonePort() {
        return properties.getStandalonePort();
    }

    public boolean isAuthRequired() {
        String envVal = readEnv("AI_AUTH_REQUIRED");
        if (!envVal.isBlank()) {
            return Boolean.parseBoolean(envVal);
        }
        return properties.isAuthRequired();
    }

    public String getConfiguredSkillsDir() {
        return firstNonBlank(readEnv("AI_SKILLS_DIR"), properties.getSkillsDir());
    }

    private String readEnv(String key) {
        String sysProp = System.getProperty(key);
        if (sysProp != null && !sysProp.isBlank()) {
            return sysProp.trim();
        }
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        String fromDotEnv = dotEnvValues.get(key);
        return (fromDotEnv != null && !fromDotEnv.isBlank()) ? fromDotEnv.trim() : "";
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return "";
    }

    private static Map<String, String> loadDotEnvFiles(List<Path> candidates) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (candidates == null) {
            return merged;
        }
        for (Path path : candidates) {
            if (path == null || !Files.isRegularFile(path)) {
                continue;
            }
            try {
                List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
                for (String rawLine : lines) {
                    String line = rawLine.trim();
                    if (line.isEmpty() || line.startsWith("#")) {
                        continue;
                    }
                    if (line.startsWith("export ")) {
                        line = line.substring("export ".length()).trim();
                    }
                    int eqIdx = line.indexOf('=');
                    if (eqIdx <= 0) {
                        continue;
                    }
                    String key = line.substring(0, eqIdx).trim();
                    String val = line.substring(eqIdx + 1).trim();
                    if ((val.startsWith("\"") && val.endsWith("\"") && val.length() >= 2)
                            || (val.startsWith("'") && val.endsWith("'") && val.length() >= 2)) {
                        val = val.substring(1, val.length() - 1);
                    }
                    merged.putIfAbsent(key, val);
                }
                log.debug("[AiEnvLoader] Loaded environment keys from {}", path.toAbsolutePath().normalize());
            } catch (IOException ex) {
                log.warn("[AiEnvLoader] Failed to read {}: {}", path, ex.getMessage());
            }
        }
        return merged;
    }
}
