package com.obs.overlay.service;

import com.obs.overlay.config.AppProperties;
import com.obs.overlay.service.music.LrcParser;
import com.obs.overlay.service.music.MusicTrackInfo;
import com.obs.overlay.service.music.NeteaseMetadataClient;
import com.obs.overlay.service.music.NeteaseMetadataClient.LocalPlaybackSnapshot;
import com.obs.overlay.service.music.NeteaseMetadataClient.TrackMetadata;
import com.obs.overlay.service.music.WindowTitleReader;
import com.obs.overlay.websocket.MessageBroadcaster;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 网易云音乐实时监听与展示服务（PRD §2.4 & §3.2）。
 *
 * <p>支持双模式实时数据获取：
 * <ul>
 *   <li>{@link ListenerMode#MODE_A}：Windows 本地窗口标题（JNA）监听 + 网易云公有 API 元数据/歌词匹配与本地缓存（非 Windows 环境自动优雅降级）。</li>
 *   <li>{@link ListenerMode#MODE_B}：本地 HTTP API / 代理服务定时轮询，实时获取播放进度、总时长、播放状态、封面与歌词。</li>
 * </ul>
 * 后台定时轮询并在歌曲切换、播放/暂停状态变更、进度推进或歌词行切换时通过 {@link MessageBroadcaster} 广播 {@code MUSIC_UPDATE} 事件。
 */
@Service
public class NeteaseMusicService {

    private static final Logger log = LoggerFactory.getLogger(NeteaseMusicService.class);

    public static final String DEFAULT_LOCAL_API_URL = "http://localhost:3000";
    public static final long DEFAULT_POLL_INTERVAL_MILLIS = 1_000L;
    public static final long MIN_POLL_INTERVAL_MILLIS = 500L;
    private static final int MAX_CACHE_ENTRIES = 256;
    private static final long FAILED_LOOKUP_RETRY_MILLIS = 60_000L;

    public enum ListenerMode {
        MODE_A, MODE_B;

        public static ListenerMode from(String value) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("listenerMode must be MODE_A or MODE_B");
            }
            return switch (value.trim().toUpperCase(Locale.ROOT)) {
                case "A", "MODE_A", "WINDOW" -> MODE_A;
                case "B", "MODE_B", "API", "HTTP" -> MODE_B;
                default -> throw new IllegalArgumentException("listenerMode must be MODE_A or MODE_B");
            };
        }
    }

    public record ParsedTitle(String songName, String artist) {
    }//不可变数据类代替传统pojo

    private record CachedMetadata(
            TrackMetadata metadata,
            List<LrcParser.LyricLine> parsedLyrics,
            boolean matchedFromRemote,
            boolean lyricAttempted,
            long cachedAtMillis
    ) {
    }

    private record CachedLyric(
            String rawLyric,
            List<LrcParser.LyricLine> parsedLyrics,
            long cachedAtMillis
    ) {
    }

    private final MessageBroadcaster broadcaster;
    private final WindowTitleReader windowTitleReader;
    private final NeteaseMetadataClient metadataClient;
    private final Clock clock;
    private AppProperties initialProperties;

    private final ReentrantLock stateLock = new ReentrantLock();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "netease-music-poller");
        thread.setDaemon(true);
        return thread;
    });

    private final ConcurrentHashMap<String, CachedMetadata> metadataCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CachedLyric> lyricCacheBySongId = new ConcurrentHashMap<>();

    private volatile ListenerMode listenerMode = ListenerMode.MODE_A;
    private volatile String localApiUrl = DEFAULT_LOCAL_API_URL;
    private volatile boolean lyricsEnabled = false;
    private volatile long pollIntervalMillis = DEFAULT_POLL_INTERVAL_MILLIS;
    private volatile boolean pollingRunning = false;
    private volatile boolean manualOverride = false;
    private volatile String lastError = "";

    private MusicTrackInfo currentTrack = MusicTrackInfo.EMPTY;
    private Map<String, Object> lastBroadcastPayload;
    private String currentModeATrackKey = "";
    private long modeATrackStartedAtMillis = 0L;
    private List<LrcParser.LyricLine> currentTrackLyrics = List.of();
    private String currentTrackRawLyric = "";
    private ScheduledFuture<?> pollTask;

    @Autowired
    public NeteaseMusicService(MessageBroadcaster broadcaster,
                               AppProperties properties,
                               WindowTitleReader windowTitleReader,
                               NeteaseMetadataClient metadataClient) {
        this(broadcaster, windowTitleReader, metadataClient, Clock.systemUTC());
        this.initialProperties = properties;
    }

    public NeteaseMusicService(MessageBroadcaster broadcaster,
                               WindowTitleReader windowTitleReader,
                               NeteaseMetadataClient metadataClient,
                               Clock clock) {
        this.broadcaster = broadcaster;
        this.windowTitleReader = windowTitleReader;
        this.metadataClient = metadataClient;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    @PostConstruct
    void applyConfiguredDefaults() {
        if (initialProperties != null) {
            AppProperties.Music config = initialProperties.getMusic();
            if (config.getListenerMode() != null && !config.getListenerMode().isBlank()) {
                this.listenerMode = ListenerMode.from(config.getListenerMode());
            }
            if (config.getLocalApiUrl() != null && !config.getLocalApiUrl().isBlank()) {
                this.localApiUrl = validateApiUrl(config.getLocalApiUrl());
            }
            this.lyricsEnabled = config.isLyricsEnabled();
            if (config.getPollIntervalMillis() >= MIN_POLL_INTERVAL_MILLIS) {
                this.pollIntervalMillis = config.getPollIntervalMillis();
            }
        }
        startPolling();
    }

    // -------------------------------------------------------------------------
    // 1. 后台定时轮询控制
    // -------------------------------------------------------------------------

    /** 启动或重启后台定时轮询任务。 */
    public void startPolling() {
        stateLock.lock();
        try {
            cancelPollTaskLocked();
            pollingRunning = true;
            pollTask = scheduler.scheduleAtFixedRate(
                    this::pollSafely,
                    pollIntervalMillis,
                    pollIntervalMillis,
                    TimeUnit.MILLISECONDS
            );
        } finally {
            stateLock.unlock();
        }
        log.info("[NeteaseMusic] Poller started (mode={}, interval={}ms)", listenerMode, pollIntervalMillis);
    }

    /** 停止后台定时轮询任务。 */
    public void stopPolling() {
        stateLock.lock();
        try {
            pollingRunning = false;
            cancelPollTaskLocked();
        } finally {
            stateLock.unlock();
        }
    }

    private void cancelPollTaskLocked() {
        if (pollTask != null) {
            pollTask.cancel(false);
            pollTask = null;
        }
    }

    private void pollSafely() {
        try {
            pollOnce();
        } catch (Throwable error) {
            lastError = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            log.debug("[NeteaseMusic] Poll cycle failed: {}", lastError);
        }
    }

    /** 执行一次即时轮询（按当前监听模式 MODE_A / MODE_B 采集并按需推送 MUSIC_UPDATE）。 */
    public MusicTrackInfo pollOnce() {
        if (listenerMode == ListenerMode.MODE_A) {
            pollModeA();
        } else {
            pollModeB();
        }
        return getCurrentTrack();
    }

    // -------------------------------------------------------------------------
    // 2. 模式 A：Windows 窗口标题监听 + 网易云公有接口元数据匹配与缓存
    // -------------------------------------------------------------------------

    private void pollModeA() {
        Optional<String> rawTitleOpt = windowTitleReader.readNeteaseWindowTitle();
        if (rawTitleOpt.isEmpty()) {
            handleNoActivePlaybackFromPoll();
            return;
        }

        ParsedTitle parsed = parseWindowTitle(rawTitleOpt.get());
        if (parsed.songName().isEmpty()) {
            handleNoActivePlaybackFromPoll();
            return;
        }

        String key = buildCacheKey(parsed.songName(), parsed.artist());
        CachedMetadata cached = resolveModeAMetadata(key, parsed.songName(), parsed.artist());

        int progress;
        boolean songSwitched;
        stateLock.lock();
        try {
            manualOverride = false;
            songSwitched = !key.equals(currentModeATrackKey) || !currentTrack.isPlaying();
            if (!key.equals(currentModeATrackKey)) {
                currentModeATrackKey = key;
                modeATrackStartedAtMillis = clock.millis();
                progress = 0;
            } else if (!currentTrack.isPlaying()) {
                // 从暂停恢复播放，以当前进度反推起始时间点
                modeATrackStartedAtMillis = clock.millis() - currentTrack.progress() * 1_000L;
                progress = currentTrack.progress();
            } else {
                long elapsedMillis = Math.max(0L, clock.millis() - modeATrackStartedAtMillis);
                progress = (int) (elapsedMillis / 1_000L);
            }
            if (cached.metadata().duration() > 0) {
                progress = Math.min(progress, cached.metadata().duration());
            }
            currentTrackLyrics = cached.parsedLyrics();
            currentTrackRawLyric = cached.metadata().rawLyric();
        } finally {
            stateLock.unlock();
        }

        String lyricLine = lyricsEnabled
                ? resolveLyricLine(cached.parsedLyrics(), cached.metadata().rawLyric(), progress)
                : "";

        TrackMetadata meta = cached.metadata();
        MusicTrackInfo next = new MusicTrackInfo(
                meta.songName().isEmpty() ? parsed.songName() : meta.songName(),
                meta.artist().isEmpty() ? parsed.artist() : meta.artist(),
                meta.album(),
                meta.coverUrl(),
                meta.duration(),
                progress,
                true,
                lyricLine
        );
        lastError = "";
        applyAndBroadcastIfChanged(next, songSwitched);
    }

    private CachedMetadata resolveModeAMetadata(String key, String songName, String artist) {
        long now = clock.millis();
        CachedMetadata existing = metadataCache.get(key);
        if (existing != null) {
            boolean shouldRetryLookup = !existing.matchedFromRemote()
                    && (now - existing.cachedAtMillis() >= FAILED_LOOKUP_RETRY_MILLIS);
            if (!shouldRetryLookup) {
                // 若此前未开启歌词，现在开启了歌词且有 songId，则补拉一次歌词并更新缓存
                if (lyricsEnabled && !existing.lyricAttempted() && !existing.metadata().songId().isEmpty()) {
                    String fetchedLyric = metadataClient
                            .fetchLyricBySongId(existing.metadata().songId(), null)
                            .orElse("");
                    CachedMetadata enriched = new CachedMetadata(
                            existing.metadata().withLyric(fetchedLyric),
                            LrcParser.parse(fetchedLyric),
                            existing.matchedFromRemote(),
                            true,
                            existing.cachedAtMillis()
                    );
                    metadataCache.put(key, enriched);
                    return enriched;
                }
                return existing;
            }
        }

        Optional<TrackMetadata> fetched = Optional.empty();
        try {
            fetched = metadataClient.searchTrackMetadata(songName, artist, lyricsEnabled);
        } catch (Exception exception) {
            lastError = exception.getMessage() == null ? "Metadata lookup failed" : exception.getMessage();
            log.debug("[NeteaseMusic] Mode A metadata lookup failed for '{} - {}': {}", songName, artist, lastError);
        }

        CachedMetadata entry;
        if (fetched.isPresent()) {
            TrackMetadata meta = fetched.get();
            entry = new CachedMetadata(
                    meta,
                    LrcParser.parse(meta.rawLyric()),
                    true,
                    lyricsEnabled,
                    now
            );
        } else {
            TrackMetadata fallback = new TrackMetadata("", songName, artist, "", "", 0, "");
            entry = new CachedMetadata(fallback, List.of(), false, false, now);
        }

        evictCacheIfFull(metadataCache);
        metadataCache.put(key, entry);
        return entry;
    }

    // -------------------------------------------------------------------------
    // 3. 模式 B：本地 HTTP API / 代理轮询
    // -------------------------------------------------------------------------

    private void pollModeB() {
        Optional<LocalPlaybackSnapshot> snapshotOpt;
        try {
            snapshotOpt = metadataClient.fetchLocalPlayback(localApiUrl);
        } catch (Exception exception) {
            lastError = exception.getMessage() == null ? "Local API poll failed" : exception.getMessage();
            log.debug("[NeteaseMusic] Mode B poll failed: {}", lastError);
            return;
        }

        if (snapshotOpt.isEmpty()) {
            handleNoActivePlaybackFromPoll();
            return;
        }

        LocalPlaybackSnapshot snapshot = snapshotOpt.get();
        String rawLyric = snapshot.rawOrPlainLyric();
        List<LrcParser.LyricLine> parsedLyrics = List.of();
        String lyricLine = "";

        if (!rawLyric.isBlank()) {
            parsedLyrics = LrcParser.parse(rawLyric);
            if (lyricsEnabled) {
                lyricLine = resolveLyricLine(parsedLyrics, rawLyric, snapshot.progress());
            }
        } else if (lyricsEnabled && !snapshot.songId().isEmpty()) {
            CachedLyric cachedLyric = resolveLyricBySongId(snapshot.songId());
            rawLyric = cachedLyric.rawLyric();
            parsedLyrics = cachedLyric.parsedLyrics();
            lyricLine = resolveLyricLine(parsedLyrics, rawLyric, snapshot.progress());
        }

        stateLock.lock();
        try {
            manualOverride = false;
            currentModeATrackKey = "";
            currentTrackLyrics = parsedLyrics;
            currentTrackRawLyric = rawLyric;
        } finally {
            stateLock.unlock();
        }

        MusicTrackInfo next = new MusicTrackInfo(
                snapshot.songName(),
                snapshot.artist(),
                snapshot.album(),
                snapshot.coverUrl(),
                snapshot.duration(),
                snapshot.progress(),
                snapshot.isPlaying(),
                lyricLine
        );
        lastError = "";
        applyAndBroadcastIfChanged(next, false);
    }

    private CachedLyric resolveLyricBySongId(String songId) {
        CachedLyric existing = lyricCacheBySongId.get(songId);
        if (existing != null) {
            return existing;
        }
        String fetched = metadataClient.fetchLyricBySongId(songId, localApiUrl).orElse("");
        CachedLyric entry = new CachedLyric(fetched, LrcParser.parse(fetched), clock.millis());
        evictCacheIfFull(lyricCacheBySongId);
        lyricCacheBySongId.put(songId, entry);
        return entry;
    }

    private void handleNoActivePlaybackFromPoll() {
        MusicTrackInfo pausedTrack = null;
        stateLock.lock();
        try {
            if (manualOverride) {
                return;
            }
            if (currentTrack.hasSong() && currentTrack.isPlaying()) {
                pausedTrack = currentTrack.withProgressAndPlaying(
                        currentTrack.progress(),
                        false,
                        lyricsEnabled ? currentTrack.lyric() : ""
                );
            }
        } finally {
            stateLock.unlock();
        }
        if (pausedTrack != null) {
            applyAndBroadcastIfChanged(pausedTrack, true);
        }
    }

    // -------------------------------------------------------------------------
    // 4. 配置切换与手动推送测试歌曲
    // -------------------------------------------------------------------------

    /** 切换监听模式（{@code MODE_A} / {@code MODE_B}），同时清除手动覆盖标记。 */
    public void setListenerMode(ListenerMode mode) {
        if (mode == null) {
            throw new IllegalArgumentException("listenerMode is required");
        }
        stateLock.lock();
        try {
            this.listenerMode = mode;
            this.manualOverride = false;
            this.currentModeATrackKey = "";
            this.lastError = "";
        } finally {
            stateLock.unlock();
        }
        log.info("[NeteaseMusic] Listener mode switched to {}", mode);
    }

    /** 配置模式 B 使用的本地网易云 HTTP API 地址。 */
    public void setLocalApiUrl(String url) {
        this.localApiUrl = validateApiUrl(url);
        log.info("[NeteaseMusic] Local API URL updated to {}", this.localApiUrl);
    }

    /** 开启或关闭歌词展示；若有正在播放的歌曲，立即重新广播最新状态。 */
    public void setLyricsEnabled(boolean enabled) {
        MusicTrackInfo updated = null;
        stateLock.lock();
        try {
            this.lyricsEnabled = enabled;
            if (currentTrack.hasSong()) {
                String nextLyric = enabled
                        ? resolveLyricLine(currentTrackLyrics, currentTrackRawLyric, currentTrack.progress())
                        : "";
                updated = currentTrack.withProgressAndPlaying(currentTrack.progress(), currentTrack.isPlaying(), nextLyric);
            }
        } finally {
            stateLock.unlock();
        }
        if (updated != null) {
            applyAndBroadcastIfChanged(updated, true);
        }
    }

    /** 动态调整轮询间隔（毫秒，最小 500ms）。 */
    public void setPollIntervalMillis(long intervalMillis) {
        if (intervalMillis < MIN_POLL_INTERVAL_MILLIS) {
            throw new IllegalArgumentException("pollIntervalMillis must be >= " + MIN_POLL_INTERVAL_MILLIS);
        }
        boolean restart;
        stateLock.lock();
        try {
            this.pollIntervalMillis = intervalMillis;
            restart = this.pollingRunning;
        } finally {
            stateLock.unlock();
        }
        if (restart) {
            startPolling();
        }
    }

    /**
     * 手动推送一条测试歌曲数据并立即广播 {@code MUSIC_UPDATE}（便于未打开网易云音乐时在 OBS 中预览效果）。
     */
    public MusicTrackInfo pushTestTrack(String songName,
                                        String artist,
                                        String album,
                                        String coverUrl,
                                        Integer duration,
                                        Integer progress,
                                        Boolean isPlaying,
                                        String lyric) {
        String effectiveSong = (songName == null || songName.isBlank()) ? "海阔天空" : songName.trim();
        String effectiveArtist = (artist == null || artist.isBlank()) ? "Beyond" : artist.trim();
        String effectiveAlbum = album == null ? "乐与怒" : album.trim();
        String effectiveCover = coverUrl == null ? "" : coverUrl.trim();
        int effectiveDuration = duration != null ? Math.max(0, duration) : 325;
        int effectiveProgress = progress != null ? Math.max(0, progress) : Math.min(112, effectiveDuration);
        boolean effectivePlaying = isPlaying == null || isPlaying;
        String rawLyric = lyric == null ? "原谅我这一生不羁放纵爱自由" : lyric;

        List<LrcParser.LyricLine> parsedLyrics = LrcParser.parse(rawLyric);
        String resolvedLyric = lyricsEnabled
                ? resolveLyricLine(parsedLyrics, rawLyric, effectiveProgress)
                : "";

        MusicTrackInfo track = new MusicTrackInfo(
                effectiveSong,
                effectiveArtist,
                effectiveAlbum,
                effectiveCover,
                effectiveDuration,
                effectiveProgress,
                effectivePlaying,
                resolvedLyric
        );

        stateLock.lock();
        try {
            manualOverride = true;
            currentTrackLyrics = parsedLyrics;
            currentTrackRawLyric = rawLyric;
        } finally {
            stateLock.unlock();
        }

        applyAndBroadcastIfChanged(track, true);
        return track;
    }

    /** 清空本地歌曲元数据与歌词缓存。 */
    public void clearCache() {
        metadataCache.clear();
        lyricCacheBySongId.clear();
    }

    // -------------------------------------------------------------------------
    // 5. 状态广播与查询
    // -------------------------------------------------------------------------

    private void applyAndBroadcastIfChanged(MusicTrackInfo next, boolean forceBroadcast) {
        Map<String, Object> payloadToBroadcast = null;
        stateLock.lock();
        try {
            Map<String, Object> candidatePayload = next.toEventData(lyricsEnabled);
            boolean changed = !Objects.equals(candidatePayload, lastBroadcastPayload);
            currentTrack = next;
            if (forceBroadcast || changed) {
                lastBroadcastPayload = candidatePayload;
                payloadToBroadcast = new LinkedHashMap<>(candidatePayload);
            }
        } finally {
            stateLock.unlock();
        }

        if (payloadToBroadcast != null) {
            broadcaster.broadcast("MUSIC_UPDATE", payloadToBroadcast);
        }
    }

    public MusicTrackInfo getCurrentTrack() {
        stateLock.lock();
        try {
            return currentTrack;
        } finally {
            stateLock.unlock();
        }
    }

    public ListenerMode getListenerMode() {
        return listenerMode;
    }

    public String getLocalApiUrl() {
        return localApiUrl;
    }

    public boolean isLyricsEnabled() {
        return lyricsEnabled;
    }

    public long getPollIntervalMillis() {
        return pollIntervalMillis;
    }

    public int getCacheSize() {
        return metadataCache.size();
    }

    /** 返回当前播放信息与监听器配置快照（供 REST API 与 Admin Dock 使用）。 */
    public Map<String, Object> status() {
        MusicTrackInfo track;
        stateLock.lock();
        try {
            track = currentTrack;
        } finally {
            stateLock.unlock();
        }

        Map<String, Object> map = new LinkedHashMap<>(track.toEventData(lyricsEnabled));
        map.put("listenerMode", listenerMode.name());
        map.put("localApiUrl", localApiUrl);
        map.put("lyricsEnabled", lyricsEnabled);
        map.put("pollIntervalMillis", pollIntervalMillis);
        map.put("pollingRunning", pollingRunning);
        map.put("manualOverride", manualOverride);
        map.put("cacheSize", metadataCache.size());
        map.put("lastError", lastError);
        return map;
    }

    // -------------------------------------------------------------------------
    // 6. 工具方法与生命周期清理
    // -------------------------------------------------------------------------

    /**
     * 解析网易云音乐窗口标题（通常为 {@code 歌名 - 歌手}，兼容末尾带 {@code - 网易云音乐} 后缀）。
     */
    public static ParsedTitle parseWindowTitle(String rawTitle) {
        if (rawTitle == null || rawTitle.isBlank()) {
            return new ParsedTitle("", "");
        }
        String cleaned = rawTitle.trim();
        String lower = cleaned.toLowerCase(Locale.ROOT);
        if (lower.endsWith(" - 网易云音乐")) {
            cleaned = cleaned.substring(0, cleaned.length() - " - 网易云音乐".length()).trim();
        } else if (lower.endsWith(" - netease cloud music")) {
            cleaned = cleaned.substring(0, cleaned.length() - " - netease cloud music".length()).trim();
        }

        int splitIdx = cleaned.lastIndexOf(" - ");
        if (splitIdx <= 0) {
            return new ParsedTitle(cleaned, "");
        }
        String songName = cleaned.substring(0, splitIdx).trim();
        String artist = cleaned.substring(splitIdx + 3).trim();
        return new ParsedTitle(songName, artist);
    }

    private static String resolveLyricLine(List<LrcParser.LyricLine> parsedLyrics, String rawLyric, int progressSeconds) {
        if (parsedLyrics != null && !parsedLyrics.isEmpty()) {
            return LrcParser.resolveLineAt(parsedLyrics, progressSeconds);
        }
        return LrcParser.resolveLineAt(rawLyric, progressSeconds);
    }

    private static String buildCacheKey(String songName, String artist) {
        return songName.trim().toLowerCase(Locale.ROOT) + "||" + artist.trim().toLowerCase(Locale.ROOT);
    }

    private static String validateApiUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("localApiUrl must not be blank");
        }
        String trimmed = rawUrl.trim();
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                throw new IllegalArgumentException("localApiUrl must start with http:// or https://");
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalArgumentException("localApiUrl must include a valid host");
            }
            return trimmed;
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Invalid localApiUrl: " + exception.getMessage());
        }
    }

    private static void evictCacheIfFull(Map<?, ?> cache) {
        if (cache.size() >= MAX_CACHE_ENTRIES) {
            cache.clear();
        }
    }

    @PreDestroy
    public void destroy() {
        stopPolling();
        scheduler.shutdownNow();
    }
}
