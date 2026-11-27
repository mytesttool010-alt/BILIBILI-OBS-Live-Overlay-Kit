package com.obs.overlay.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * External configuration for the overlay modules.  Keeping these settings in
 * one typed object makes the values available to later modules without
 * coupling them to the YAML file format.
 */
@ConfigurationProperties(prefix = "overlay")
public class AppProperties {
    private final Timer timer = new Timer();
    private final Danmaku danmaku = new Danmaku();
    private final Pk pk = new Pk();
    private final Music music = new Music();

    public Timer getTimer() { return timer; }
    public Danmaku getDanmaku() { return danmaku; }
    public Pk getPk() { return pk; }
    public Music getMusic() { return music; }

    public static class Timer {
        private String mode = "COUNTDOWN";
        private long initialSeconds = 0;
        private String timeZone = "Asia/Shanghai";
        private String format = "HH:mm:ss";

        public String getMode() { return mode; }
        public void setMode(String mode) { this.mode = mode; }
        public long getInitialSeconds() { return initialSeconds; }
        public void setInitialSeconds(long initialSeconds) { this.initialSeconds = initialSeconds; }
        public String getTimeZone() { return timeZone; }
        public void setTimeZone(String timeZone) { this.timeZone = timeZone; }
        public String getFormat() { return format; }
        public void setFormat(String format) { this.format = format; }
    }

    public static class Danmaku {
        private String platform = "mock";
        private String roomId = "";
        /** 可选：B 站浏览器 Cookie（含 buvid3 / SESSDATA，非推流密钥），用于解除风控与用户名脱敏。 */
        private String cookie = "";
        private String douyuHost = "danmuproxy.douyu.com";
        private int douyuPort = 8601;
        private boolean autoConnect = false;
        private List<String> blockedWords = new ArrayList<>();
        private boolean filterSpam = true;
        private long spamWindowMillis = 5000;
        private int spamMaxMessages = 3;
        private boolean minimumBadgeEnabled = false;
        private int minimumBadgeLevel = 0;
        private long reconnectInitialDelayMillis = 2000;
        private long reconnectMaxDelayMillis = 60000;
        private boolean pkForwardingEnabled = true;
        private boolean timerLinkageEnabled = true;
        private int giftTimerDeltaSeconds = 0;
        private Map<String, Integer> keywordTimerRules = new LinkedHashMap<>();

        public String getPlatform() { return platform; }
        public void setPlatform(String platform) { this.platform = platform; }
        public String getRoomId() { return roomId; }
        public void setRoomId(String roomId) { this.roomId = roomId; }
        public String getCookie() { return cookie; }
        public void setCookie(String cookie) { this.cookie = cookie == null ? "" : cookie; }
        public String getDouyuHost() { return douyuHost; }
        public void setDouyuHost(String douyuHost) { this.douyuHost = douyuHost; }
        public int getDouyuPort() { return douyuPort; }
        public void setDouyuPort(int douyuPort) { this.douyuPort = douyuPort; }
        public boolean isAutoConnect() { return autoConnect; }
        public void setAutoConnect(boolean autoConnect) { this.autoConnect = autoConnect; }
        public List<String> getBlockedWords() { return blockedWords; }
        public void setBlockedWords(List<String> blockedWords) {
            this.blockedWords = blockedWords == null ? new ArrayList<>() : new ArrayList<>(blockedWords);
        }
        public boolean isFilterSpam() { return filterSpam; }
        public void setFilterSpam(boolean filterSpam) { this.filterSpam = filterSpam; }
        public long getSpamWindowMillis() { return spamWindowMillis; }
        public void setSpamWindowMillis(long spamWindowMillis) { this.spamWindowMillis = spamWindowMillis; }
        public int getSpamMaxMessages() { return spamMaxMessages; }
        public void setSpamMaxMessages(int spamMaxMessages) { this.spamMaxMessages = spamMaxMessages; }
        public boolean isMinimumBadgeEnabled() { return minimumBadgeEnabled; }
        public void setMinimumBadgeEnabled(boolean minimumBadgeEnabled) { this.minimumBadgeEnabled = minimumBadgeEnabled; }
        public int getMinimumBadgeLevel() { return minimumBadgeLevel; }
        public void setMinimumBadgeLevel(int minimumBadgeLevel) { this.minimumBadgeLevel = minimumBadgeLevel; }
        public long getReconnectInitialDelayMillis() { return reconnectInitialDelayMillis; }
        public void setReconnectInitialDelayMillis(long reconnectInitialDelayMillis) { this.reconnectInitialDelayMillis = reconnectInitialDelayMillis; }
        public long getReconnectMaxDelayMillis() { return reconnectMaxDelayMillis; }
        public void setReconnectMaxDelayMillis(long reconnectMaxDelayMillis) { this.reconnectMaxDelayMillis = reconnectMaxDelayMillis; }
        public boolean isPkForwardingEnabled() { return pkForwardingEnabled; }
        public void setPkForwardingEnabled(boolean pkForwardingEnabled) { this.pkForwardingEnabled = pkForwardingEnabled; }
        public boolean isTimerLinkageEnabled() { return timerLinkageEnabled; }
        public void setTimerLinkageEnabled(boolean timerLinkageEnabled) { this.timerLinkageEnabled = timerLinkageEnabled; }
        public int getGiftTimerDeltaSeconds() { return giftTimerDeltaSeconds; }
        public void setGiftTimerDeltaSeconds(int giftTimerDeltaSeconds) { this.giftTimerDeltaSeconds = giftTimerDeltaSeconds; }
        public Map<String, Integer> getKeywordTimerRules() { return keywordTimerRules; }
        public void setKeywordTimerRules(Map<String, Integer> keywordTimerRules) {
            this.keywordTimerRules = keywordTimerRules == null
                    ? new LinkedHashMap<>()
                    : new LinkedHashMap<>(keywordTimerRules);
        }
    }

    public static class Pk {
        private String keywordA = "A";
        private String keywordB = "B";
        /** WINDOW uses the recent window; CUMULATIVE retains all hits. */
        private String mode = "WINDOW";
        private long windowSeconds = 30;
        private int thresholdHigh = 10;
        private int thresholdLow = 2;

        public String getKeywordA() { return keywordA; }
        public void setKeywordA(String keywordA) { this.keywordA = keywordA; }
        public String getKeywordB() { return keywordB; }
        public void setKeywordB(String keywordB) { this.keywordB = keywordB; }
        public String getMode() { return mode; }
        public void setMode(String mode) { this.mode = mode; }
        public long getWindowSeconds() { return windowSeconds; }
        public void setWindowSeconds(long windowSeconds) { this.windowSeconds = windowSeconds; }
        public int getThresholdHigh() { return thresholdHigh; }
        public void setThresholdHigh(int thresholdHigh) { this.thresholdHigh = thresholdHigh; }
        public int getThresholdLow() { return thresholdLow; }
        public void setThresholdLow(int thresholdLow) { this.thresholdLow = thresholdLow; }
    }

    public static class Music {
        /** A = Windows window-title listener; B = local HTTP API / proxy. */
        private String listenerMode = "A";
        private String localApiUrl = "http://localhost:3000";
        private boolean lyricsEnabled = false;
        private long pollIntervalMillis = 1000;

        public String getListenerMode() { return listenerMode; }
        public void setListenerMode(String listenerMode) { this.listenerMode = listenerMode; }
        public String getLocalApiUrl() { return localApiUrl; }
        public void setLocalApiUrl(String localApiUrl) { this.localApiUrl = localApiUrl; }
        public boolean isLyricsEnabled() { return lyricsEnabled; }
        public void setLyricsEnabled(boolean lyricsEnabled) { this.lyricsEnabled = lyricsEnabled; }
        public long getPollIntervalMillis() { return pollIntervalMillis; }
        public void setPollIntervalMillis(long pollIntervalMillis) { this.pollIntervalMillis = pollIntervalMillis; }
    }
}
