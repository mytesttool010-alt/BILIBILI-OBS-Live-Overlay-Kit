package com.obs.overlay.service.music;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 当前正在播放的歌曲状态模型，字段与 PRD §3.2 {@code MUSIC_UPDATE} 协议严格对齐。
 */
public record MusicTrackInfo(
        String songName,
        String artist,
        String album,
        String coverUrl,
        int duration,
        int progress,
        boolean isPlaying,
        String lyric
) {
    public static final MusicTrackInfo EMPTY = new MusicTrackInfo("", "", "", "", 0, 0, false, "");

    public MusicTrackInfo {
        songName = songName == null ? "" : songName.trim();
        artist = artist == null ? "" : artist.trim();
        album = album == null ? "" : album.trim();
        coverUrl = coverUrl == null ? "" : coverUrl.trim();
        duration = Math.max(0, duration);
        progress = duration > 0 ? Math.max(0, Math.min(progress, duration)) : Math.max(0, progress);
        lyric = lyric == null ? "" : lyric.trim();
    }

    public boolean hasSong() {
        return !songName.isEmpty();
    }

    public MusicTrackInfo withProgressAndPlaying(int nextProgress, boolean nextPlaying, String nextLyric) {
        return new MusicTrackInfo(songName, artist, album, coverUrl, duration, nextProgress, nextPlaying, nextLyric);
    }

    /**
     * 构造 {@code MUSIC_UPDATE} 的 {@code data} 负载（包含 PRD §3.2 全部核心字段及扩展歌词字段）。
     */
    public Map<String, Object> toEventData(boolean includeLyric) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("songName", songName);
        data.put("artist", artist);
        data.put("album", album);
        data.put("coverUrl", coverUrl);
        data.put("duration", duration);
        data.put("progress", progress);
        data.put("isPlaying", isPlaying);
        data.put("lyric", includeLyric ? lyric : "");
        return data;
    }
}
