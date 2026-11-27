package com.obs.overlay.service.music;

import java.util.Optional;

/**
 * 网易云音乐元数据查询（模式 A 公有接口匹配）与本地 HTTP API 轮询（模式 B）抽象客户端。
 */
public interface NeteaseMetadataClient {

    /** 模式 A 检索并缓存的歌曲静态元数据。 */
    record TrackMetadata(
            String songId,
            String songName,
            String artist,
            String album,
            String coverUrl,
            int duration,
            String rawLyric
    ) {
        public TrackMetadata {
            songId = songId == null ? "" : songId.trim();
            songName = songName == null ? "" : songName.trim();
            artist = artist == null ? "" : artist.trim();
            album = album == null ? "" : album.trim();
            coverUrl = coverUrl == null ? "" : coverUrl.trim();
            duration = Math.max(0, duration);
            rawLyric = rawLyric == null ? "" : rawLyric;
        }

        public TrackMetadata withLyric(String nextLyric) {
            return new TrackMetadata(songId, songName, artist, album, coverUrl, duration, nextLyric);
        }
    }

    /** 模式 B 从本地 HTTP API / 代理轮询获取的实时播放快照。 */
    record LocalPlaybackSnapshot(
            String songId,
            String songName,
            String artist,
            String album,
            String coverUrl,
            int duration,
            int progress,
            boolean isPlaying,
            String rawOrPlainLyric
    ) {
        public LocalPlaybackSnapshot {
            songId = songId == null ? "" : songId.trim();
            songName = songName == null ? "" : songName.trim();
            artist = artist == null ? "" : artist.trim();
            album = album == null ? "" : album.trim();
            coverUrl = coverUrl == null ? "" : coverUrl.trim();
            duration = Math.max(0, duration);
            progress = Math.max(0, progress);
            rawOrPlainLyric = rawOrPlainLyric == null ? "" : rawOrPlainLyric;
        }
    }

    /** 根据歌名与歌手检索专辑、封面、总时长（以及可选的 LRC 歌词）。 */
    Optional<TrackMetadata> searchTrackMetadata(String songName, String artist, boolean fetchLyric);

    /** 根据歌曲 ID 获取 LRC 歌词（优先尝试 localApiBaseUrl，回退至网易云公有接口）。 */
    Optional<String> fetchLyricBySongId(String songId, String localApiBaseUrl);

    /** 轮询本地网易云 API / 代理服务获取当前播放快照。 */
    Optional<LocalPlaybackSnapshot> fetchLocalPlayback(String localApiUrl);
}
