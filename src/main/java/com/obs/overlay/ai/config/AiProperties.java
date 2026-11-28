package com.obs.overlay.ai.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 纯 Java AI 副驾驶配置项（绑定 {@code ai.*} 前缀，同时支持从环境变量和 .env 文件回退读取）。
 */
@ConfigurationProperties(prefix = "ai")
public class AiProperties {

    /** 独立单挂端口（默认 3001；设为 <= 0 可禁用独立端口，若端口被占用则优雅降级仅使用 8080）。 */
    private int standalonePort = 3001;

    /** 是否强制要求 Supabase 账号登录（false=本地免登录模式，配置/预设/审计加密存本地 data/；true=Supabase 云端 RLS）。 */
    private boolean authRequired = false;

    private String supabaseUrl = "https://hcwqdelmtbysqexbcavh.supabase.co";
    private String supabasePublishableKey = "";
    private String configEncryptionSecret = "";
    private String defaultObsBackendUrl = "http://localhost:8080";
    private String skillsDir = "";

    public int getStandalonePort() {
        return standalonePort;
    }

    public void setStandalonePort(int standalonePort) {
        this.standalonePort = standalonePort;
    }

    public boolean isAuthRequired() {
        return authRequired;
    }

    public void setAuthRequired(boolean authRequired) {
        this.authRequired = authRequired;
    }

    public String getSupabaseUrl() {
        return supabaseUrl;
    }

    public void setSupabaseUrl(String supabaseUrl) {
        this.supabaseUrl = supabaseUrl == null ? "" : supabaseUrl.trim();
    }

    public String getSupabasePublishableKey() {
        return supabasePublishableKey;
    }

    public void setSupabasePublishableKey(String supabasePublishableKey) {
        this.supabasePublishableKey = supabasePublishableKey == null ? "" : supabasePublishableKey.trim();
    }

    public String getConfigEncryptionSecret() {
        return configEncryptionSecret;
    }

    public void setConfigEncryptionSecret(String configEncryptionSecret) {
        this.configEncryptionSecret = configEncryptionSecret == null ? "" : configEncryptionSecret.trim();
    }

    public String getDefaultObsBackendUrl() {
        return defaultObsBackendUrl;
    }

    public void setDefaultObsBackendUrl(String defaultObsBackendUrl) {
        this.defaultObsBackendUrl = defaultObsBackendUrl == null ? "" : defaultObsBackendUrl.trim();
    }

    public String getSkillsDir() {
        return skillsDir;
    }

    public void setSkillsDir(String skillsDir) {
        this.skillsDir = skillsDir == null ? "" : skillsDir.trim();
    }
}
