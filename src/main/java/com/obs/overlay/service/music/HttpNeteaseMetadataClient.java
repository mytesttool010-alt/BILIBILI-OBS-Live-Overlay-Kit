package com.obs.overlay.service.music;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 基于 JDK 17 {@link HttpClient} 的网易云音乐公有 API & 本地代理 HTTP 客户端实现。
 */
@Component
public class HttpNeteaseMetadataClient implements NeteaseMetadataClient {

    private static final Logger log = LoggerFactory.getLogger(HttpNeteaseMetadataClient.class);

    private static final String PUBLIC_SEARCH_URL = "https://music.163.com/api/search/get/web?csrf_token=&type=1&limit=5&s=";
    private static final String PUBLIC_DETAIL_URL = "https://music.163.com/api/song/detail/?id=%s&ids=[%s]";
    private static final String PUBLIC_LYRIC_URL = "https://music.163.com/api/song/lyric?id=%s&lv=1&tv=-1";
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36";
    private static final List<String> DEFAULT_LOCAL_PATHS = List.of("/now-playing", "/current", "/playing", "/");

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Autowired
    public HttpNeteaseMetadataClient(ObjectMapper objectMapper) {
        this(objectMapper, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build());
    }

    HttpNeteaseMetadataClient(ObjectMapper objectMapper, HttpClient httpClient) {
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
    }

    @Override
    public Optional<TrackMetadata> searchTrackMetadata(String songName, String artist, boolean fetchLyric) {
        if (songName == null || songName.isBlank()) {
            return Optional.empty();
        }
        String query = (artist == null || artist.isBlank()) ? songName.trim() : (songName.trim() + " " + artist.trim());
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
        Optional<String> searchBody = httpGet(PUBLIC_SEARCH_URL + encoded, true);
        if (searchBody.isEmpty()) {
            return Optional.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(searchBody.get());
            JsonNode songs = root.path("result").path("songs");
            if (!songs.isArray() || songs.isEmpty()) {
                return Optional.empty();
            }
            JsonNode best = pickBestMatch(songs, songName, artist);
            String songId = best.path("id").asText("");
            String matchedName = best.path("name").asText(songName);
            String matchedArtist = extractArtists(best.path("artists"), artist);
            String album = best.path("album").path("name").asText("");
            String coverUrl = best.path("album").path("picUrl").asText("");
            int duration = normalizeDurationSeconds(best.path("duration").asLong(0), true);

            // /api/search/get/web 通常不返回 album.picUrl，通过 song/detail 补全封面与专辑信息
            if (!songId.isEmpty() && (coverUrl.isEmpty() || album.isEmpty() || duration == 0)) {
                Optional<TrackMetadata> detail = fetchPublicSongDetail(songId, matchedName, matchedArtist);
                if (detail.isPresent()) {
                    TrackMetadata d = detail.get();
                    if (!d.album().isEmpty()) {
                        album = d.album();
                    }
                    if (!d.coverUrl().isEmpty()) {
                        coverUrl = d.coverUrl();
                    }
                    if (d.duration() > 0) {
                        duration = d.duration();
                    }
                }
            }

            String lyric = "";
            if (fetchLyric && !songId.isEmpty()) {
                lyric = fetchLyricBySongId(songId, null).orElse("");
            }

            return Optional.of(new TrackMetadata(songId, matchedName, matchedArtist, album, coverUrl, duration, lyric));
        } catch (Exception exception) {
            log.debug("[NeteaseMusic] Failed to parse public search response: {}", exception.getMessage());
            return Optional.empty();
        }
    }

    private Optional<TrackMetadata> fetchPublicSongDetail(String songId, String fallbackName, String fallbackArtist) {
        String url = String.format(PUBLIC_DETAIL_URL, songId, songId);
        Optional<String> body = httpGet(url, true);
        if (body.isEmpty()) {
            return Optional.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(body.get());
            JsonNode songs = root.path("songs");
            if (!songs.isArray() || songs.isEmpty()) {
                return Optional.empty();
            }
            JsonNode song = songs.get(0);
            String name = song.path("name").asText(fallbackName);
            String artist = extractArtists(song.path("artists"), fallbackArtist);
            JsonNode albumNode = song.path("album");
            String album = albumNode.path("name").asText("");
            String coverUrl = albumNode.path("picUrl").asText("");
            int duration = normalizeDurationSeconds(song.path("duration").asLong(0), true);
            return Optional.of(new TrackMetadata(songId, name, artist, album, coverUrl, duration, ""));
        } catch (Exception exception) {
            log.debug("[NeteaseMusic] Failed to parse song detail for {}: {}", songId, exception.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public Optional<String> fetchLyricBySongId(String songId, String localApiBaseUrl) {
        if (songId == null || songId.isBlank()) {
            return Optional.empty();
        }
        String trimmedId = songId.trim();
        if (localApiBaseUrl != null && !localApiBaseUrl.isBlank()) {
            String base = stripTrailingSlash(localApiBaseUrl.trim());
            Optional<String> localBody = httpGet(base + "/lyric?id=" + URLEncoder.encode(trimmedId, StandardCharsets.UTF_8), false);
            Optional<String> parsedLocal = localBody.flatMap(this::parseLyricJson);
            if (parsedLocal.isPresent()) {
                return parsedLocal;
            }
        }
        String publicUrl = String.format(PUBLIC_LYRIC_URL, URLEncoder.encode(trimmedId, StandardCharsets.UTF_8));
        return httpGet(publicUrl, true).flatMap(this::parseLyricJson);
    }

    @Override
    public Optional<LocalPlaybackSnapshot> fetchLocalPlayback(String localApiUrl) {
        if (localApiUrl == null || localApiUrl.isBlank()) {
            return Optional.empty();
        }
        List<String> candidates = buildLocalCandidateUrls(localApiUrl.trim());
        for (String url : candidates) {
            Optional<String> body = httpGet(url, false);
            if (body.isEmpty()) {
                continue;
            }
            Optional<LocalPlaybackSnapshot> snapshot = parseLocalPlaybackJson(body.get());
            if (snapshot.isPresent()) {
                return snapshot;
            }
        }
        return Optional.empty();
    }

    /**
     * 解析模式 B 本地 HTTP API 返回的 JSON（兼容直接字段及嵌套 {@code data/song/track} 结构）。
     */
    public Optional<LocalPlaybackSnapshot> parseLocalPlaybackJson(String json) {
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            if (!root.isObject()) {
                return Optional.empty();
            }
            JsonNode payload = unwrapPayload(root);
            JsonNode songNode = payload.has("song") && payload.path("song").isObject()
                    ? payload.path("song")
                    : (payload.has("track") && payload.path("track").isObject() ? payload.path("track") : payload);

            String songName = firstNonBlank(
                    songNode.path("songName").asText(""),
                    songNode.path("name").asText(""),
                    songNode.path("title").asText(""),
                    payload.path("songName").asText("")
            );
            String songId = firstNonBlank(
                    songNode.path("songId").asText(""),
                    songNode.path("id").asText(""),
                    payload.path("songId").asText("")
            );
            String artist = extractLocalArtist(songNode, payload);
            String album = extractAlbumName(songNode, payload);
            String coverUrl = extractCoverUrl(songNode, payload);

            int duration = extractDurationSeconds(songNode, payload);
            int progress = extractProgressSeconds(payload, songNode, duration);
            boolean isPlaying = extractIsPlaying(payload, songNode, !songName.isEmpty());
            String lyric = firstNonBlank(
                    payload.path("lyric").asText(""),
                    payload.path("currentLyric").asText(""),
                    payload.path("lrc").path("lyric").asText(""),
                    payload.path("lrc").asText(""),
                    songNode.path("lyric").asText("")
            );

            if (songName.isEmpty() && !payload.has("isPlaying") && !payload.has("playing") && !payload.has("paused")) {
                return Optional.empty();
            }

            return Optional.of(new LocalPlaybackSnapshot(
                    songId, songName, artist, album, coverUrl, duration, progress, isPlaying, lyric
            ));
        } catch (Exception exception) {
            log.debug("[NeteaseMusic] Failed to parse local API JSON: {}", exception.getMessage());
            return Optional.empty();
        }
    }

    private Optional<String> parseLyricJson(String json) {
        try {
            JsonNode root = objectMapper.readTree(json);
            String lrc = root.path("lrc").path("lyric").asText("");
            if (lrc.isBlank()) {
                lrc = root.path("lyric").asText("");
            }
            return lrc.isBlank() ? Optional.empty() : Optional.of(lrc);
        } catch (Exception exception) {
            return Optional.empty();
        }
    }

    private Optional<String> httpGet(String url, boolean neteaseHeaders) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(4))
                    .GET()
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json");
            if (neteaseHeaders) {
                builder.header("Referer", "https://music.163.com/");
            }
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return Optional.ofNullable(response.body());
            }
            return Optional.empty();
        } catch (Exception exception) {
            log.debug("[NeteaseMusic] HTTP GET {} failed: {}", url, exception.getMessage());
            return Optional.empty();
        }
    }

    private static List<String> buildLocalCandidateUrls(String rawUrl) {
        try {
            URI uri = URI.create(rawUrl);
            String path = uri.getPath();
            if (path != null && !path.isEmpty() && !"/".equals(path)) {
                return List.of(rawUrl);
            }
            String base = stripTrailingSlash(rawUrl);
            List<String> urls = new ArrayList<>();
            for (String suffix : DEFAULT_LOCAL_PATHS) {
                urls.add("/".equals(suffix) ? (base + "/") : (base + suffix));
            }
            return urls;
        } catch (IllegalArgumentException exception) {
            return List.of();
        }
    }

    private static JsonNode unwrapPayload(JsonNode root) {
        if (root.has("data") && root.path("data").isObject()) {
            return root.path("data");
        }
        return root;
    }

    private static JsonNode pickBestMatch(JsonNode songs, String songName, String artist) {
        String targetSong = songName.trim().toLowerCase(Locale.ROOT);
        String targetArtist = artist == null ? "" : artist.trim().toLowerCase(Locale.ROOT);
        JsonNode best = songs.get(0);
        int bestScore = -1;
        for (JsonNode song : songs) {
            int score = 0;
            String candidateName = song.path("name").asText("").toLowerCase(Locale.ROOT);
            String candidateArtist = extractArtists(song.path("artists"), "").toLowerCase(Locale.ROOT);
            if (candidateName.equals(targetSong)) {
                score += 4;
            } else if (candidateName.contains(targetSong) || targetSong.contains(candidateName)) {
                score += 2;
            }
            if (!targetArtist.isEmpty()) {
                if (candidateArtist.equals(targetArtist)) {
                    score += 4;
                } else if (candidateArtist.contains(targetArtist) || targetArtist.contains(candidateArtist)) {
                    score += 2;
                }
            }
            if (score > bestScore) {
                bestScore = score;
                best = song;
            }
        }
        return best;
    }

    private static String extractArtists(JsonNode artistsNode, String fallback) {
        if (artistsNode == null || artistsNode.isMissingNode() || artistsNode.isNull()) {
            return fallback == null ? "" : fallback;
        }
        if (artistsNode.isTextual()) {
            return artistsNode.asText("");
        }
        if (artistsNode.isArray() && !artistsNode.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (JsonNode item : artistsNode) {
                String name = item.isTextual() ? item.asText("") : item.path("name").asText("");
                if (!name.isBlank()) {
                    names.add(name.trim());
                }
            }
            if (!names.isEmpty()) {
                return String.join(" / ", names);
            }
        }
        return fallback == null ? "" : fallback;
    }

    private static String extractLocalArtist(JsonNode songNode, JsonNode payload) {
        String direct = firstNonBlank(
                songNode.path("artist").asText(""),
                payload.path("artist").asText("")
        );
        if (!direct.isEmpty()) {
            return direct;
        }
        String fromArray = extractArtists(songNode.path("artists"), "");
        if (!fromArray.isEmpty()) {
            return fromArray;
        }
        fromArray = extractArtists(songNode.path("ar"), "");
        if (!fromArray.isEmpty()) {
            return fromArray;
        }
        return extractArtists(payload.path("artists"), "");
    }

    private static String extractAlbumName(JsonNode songNode, JsonNode payload) {
        JsonNode albumNode = songNode.path("album");
        if (albumNode.isTextual() && !albumNode.asText("").isBlank()) {
            return albumNode.asText("").trim();
        }
        if (albumNode.isObject() && !albumNode.path("name").asText("").isBlank()) {
            return albumNode.path("name").asText("").trim();
        }
        JsonNode alNode = songNode.path("al");
        if (alNode.isObject() && !alNode.path("name").asText("").isBlank()) {
            return alNode.path("name").asText("").trim();
        }
        if (payload.path("album").isTextual()) {
            return payload.path("album").asText("").trim();
        }
        return payload.path("album").path("name").asText("").trim();
    }

    private static String extractCoverUrl(JsonNode songNode, JsonNode payload) {
        return firstNonBlank(
                payload.path("coverUrl").asText(""),
                songNode.path("coverUrl").asText(""),
                payload.path("cover").asText(""),
                songNode.path("cover").asText(""),
                songNode.path("picUrl").asText(""),
                songNode.path("album").path("picUrl").asText(""),
                songNode.path("al").path("picUrl").asText(""),
                payload.path("album").path("picUrl").asText("")
        );
    }

    private static int extractDurationSeconds(JsonNode songNode, JsonNode payload) {
        if (payload.has("durationMs") && payload.path("durationMs").isNumber()) {
            return normalizeDurationSeconds(payload.path("durationMs").asLong(0), true);
        }
        if (songNode.has("dt") && songNode.path("dt").isNumber()) {
            return normalizeDurationSeconds(songNode.path("dt").asLong(0), true);
        }
        if (payload.has("duration") && payload.path("duration").isNumber()) {
            return normalizeDurationSeconds(payload.path("duration").asLong(0), false);
        }
        if (songNode.has("duration") && songNode.path("duration").isNumber()) {
            return normalizeDurationSeconds(songNode.path("duration").asLong(0), false);
        }
        return 0;
    }

    private static int extractProgressSeconds(JsonNode payload, JsonNode songNode, int durationSeconds) {
        if (payload.has("progressMs") && payload.path("progressMs").isNumber()) {
            return normalizeDurationSeconds(payload.path("progressMs").asLong(0), true);
        }
        long raw = 0;
        if (payload.has("progress") && payload.path("progress").isNumber()) {
            raw = Math.round(payload.path("progress").asDouble(0));
        } else if (payload.has("currentTime") && payload.path("currentTime").isNumber()) {
            raw = Math.round(payload.path("currentTime").asDouble(0));
        } else if (payload.has("position") && payload.path("position").isNumber()) {
            raw = Math.round(payload.path("position").asDouble(0));
        } else if (songNode.has("progress") && songNode.path("progress").isNumber()) {
            raw = Math.round(songNode.path("progress").asDouble(0));
        }
        if (raw <= 0) {
            return 0;
        }
        boolean looksLikeMillis = durationSeconds > 0 ? raw > durationSeconds * 10L : raw > 36_000L;
        return looksLikeMillis ? (int) (raw / 1000L) : (int) raw;
    }

    private static boolean extractIsPlaying(JsonNode payload, JsonNode songNode, boolean fallback) {
        if (payload.has("isPlaying") && payload.path("isPlaying").isBoolean()) {
            return payload.path("isPlaying").asBoolean();
        }
        if (payload.has("playing") && payload.path("playing").isBoolean()) {
            return payload.path("playing").asBoolean();
        }
        if (payload.has("paused") && payload.path("paused").isBoolean()) {
            return !payload.path("paused").asBoolean();
        }
        if (songNode.has("isPlaying") && songNode.path("isPlaying").isBoolean()) {
            return songNode.path("isPlaying").asBoolean();
        }
        return fallback;
    }

    private static int normalizeDurationSeconds(long rawValue, boolean alwaysMillis) {
        if (rawValue <= 0) {
            return 0;
        }
        if (alwaysMillis || rawValue > 36_000L) {
            return (int) Math.round(rawValue / 1000.0);
        }
        return (int) rawValue;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private static String stripTrailingSlash(String url) {
        String result = url;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
