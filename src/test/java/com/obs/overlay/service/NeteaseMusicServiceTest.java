package com.obs.overlay.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.obs.overlay.service.NeteaseMusicService.ListenerMode;
import com.obs.overlay.service.NeteaseMusicService.ParsedTitle;
import com.obs.overlay.service.music.HttpNeteaseMetadataClient;
import com.obs.overlay.service.music.LrcParser;
import com.obs.overlay.service.music.MusicTrackInfo;
import com.obs.overlay.service.music.NeteaseMetadataClient;
import com.obs.overlay.service.music.NeteaseMetadataClient.LocalPlaybackSnapshot;
import com.obs.overlay.service.music.NeteaseMetadataClient.TrackMetadata;
import com.obs.overlay.service.music.WindowTitleReader;
import com.obs.overlay.websocket.MessageBroadcaster;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class NeteaseMusicServiceTest {

    private MessageBroadcaster broadcaster;
    private NeteaseMetadataClient metadataClient;
    private AtomicReference<String> simulatedWindowTitle;
    private MutableClock clock;
    private NeteaseMusicService musicService;

    @BeforeEach
    void setUp() {
        broadcaster = mock(MessageBroadcaster.class);
        metadataClient = mock(NeteaseMetadataClient.class);
        simulatedWindowTitle = new AtomicReference<>(null);
        clock = new MutableClock(1_700_000_000_000L);
        WindowTitleReader windowReader = () -> Optional.ofNullable(simulatedWindowTitle.get());
        musicService = new NeteaseMusicService(broadcaster, windowReader, metadataClient, clock);
    }

    @AfterEach
    void tearDown() {
        musicService.destroy();
    }

    @Test
    @DisplayName("窗口标题解析支持标准格式与带网易云后缀格式")
    void parsesNeteaseWindowTitlesCorrectly() {
        ParsedTitle standard = NeteaseMusicService.parseWindowTitle("海阔天空 - Beyond");
        assertEquals("海阔天空", standard.songName());
        assertEquals("Beyond", standard.artist());

        ParsedTitle withSuffix = NeteaseMusicService.parseWindowTitle("夜曲 - 周杰伦 - 网易云音乐");
        assertEquals("夜曲", withSuffix.songName());
        assertEquals("周杰伦", withSuffix.artist());

        ParsedTitle withHyphenInSong = NeteaseMusicService.parseWindowTitle("A - B - ArtistName");
        assertEquals("A - B", withHyphenInSong.songName());
        assertEquals("ArtistName", withHyphenInSong.artist());
    }

    @Test
    @DisplayName("模式 A：读取窗口标题、命中公有元数据并走本地缓存，推进进度并检测暂停")
    void modeAPollsWindowTitleCachesMetadataAndTracksProgress() {
        musicService.setListenerMode(ListenerMode.MODE_A);
        musicService.setLyricsEnabled(true);

        String sampleLrc = """
                [00:00.00]今天我 寒夜里看雪飘过
                [00:05.00]怀着冷却了的心窝漂远方
                """;
        when(metadataClient.searchTrackMetadata("海阔天空", "Beyond", true))
                .thenReturn(Optional.of(new TrackMetadata(
                        "347230",
                        "海阔天空",
                        "Beyond",
                        "乐与怒",
                        "http://p1.music.126.net/cover.jpg",
                        325,
                        sampleLrc
                )));

        simulatedWindowTitle.set("海阔天空 - Beyond");
        MusicTrackInfo first = musicService.pollOnce();
        assertEquals("海阔天空", first.songName());
        assertEquals("Beyond", first.artist());
        assertEquals("乐与怒", first.album());
        assertEquals("http://p1.music.126.net/cover.jpg", first.coverUrl());
        assertEquals(325, first.duration());
        assertEquals(0, first.progress());
        assertTrue(first.isPlaying());
        assertEquals("今天我 寒夜里看雪飘过", first.lyric());
        assertEquals(1, musicService.getCacheSize());

        // 推进 6 秒后再次轮询：必须命中本地缓存（searchTrackMetadata 仍只调用 1 次），且进度与歌词同步推进
        clock.advanceMillis(6_000L);
        MusicTrackInfo second = musicService.pollOnce();
        assertEquals(6, second.progress());
        assertEquals("怀着冷却了的心窝漂远方", second.lyric());
        verify(metadataClient, times(1)).searchTrackMetadata("海阔天空", "Beyond", true);

        // 窗口消失后自动判定为暂停并广播
        simulatedWindowTitle.set(null);
        MusicTrackInfo paused = musicService.pollOnce();
        assertFalse(paused.isPlaying());

        verify(broadcaster, times(3)).broadcast(eq("MUSIC_UPDATE"), any(Map.class));
    }

    @Test
    @DisplayName("模式 B：轮询本地 HTTP API，状态未变化不重复广播，状态变化时广播完整 MUSIC_UPDATE")
    void modeBPollsLocalApiAndBroadcastsOnlyOnChanges() {
        musicService.setListenerMode(ListenerMode.MODE_B);
        musicService.setLocalApiUrl("http://localhost:3000/now-playing");
        musicService.setLyricsEnabled(false);

        LocalPlaybackSnapshot snap1 = new LocalPlaybackSnapshot(
                "101", "晴天", "周杰伦", "叶惠美", "http://cover/1.jpg", 269, 45, true,
                "[00:40.00]故事的小黄花"
        );
        when(metadataClient.fetchLocalPlayback("http://localhost:3000/now-playing"))
                .thenReturn(Optional.of(snap1));

        musicService.pollOnce();
        // 相同状态再次轮询，不应重复广播
        musicService.pollOnce();
        verify(broadcaster, times(1)).broadcast(eq("MUSIC_UPDATE"), any(Map.class));

        // 进度推进后应触发新一轮广播
        LocalPlaybackSnapshot snap2 = new LocalPlaybackSnapshot(
                "101", "晴天", "周杰伦", "叶惠美", "http://cover/1.jpg", 269, 47, true,
                "[00:40.00]故事的小黄花"
        );
        when(metadataClient.fetchLocalPlayback("http://localhost:3000/now-playing"))
                .thenReturn(Optional.of(snap2));

        musicService.pollOnce();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(broadcaster, times(2)).broadcast(eq("MUSIC_UPDATE"), captor.capture());

        Map<String, Object> payload = captor.getValue();
        assertEquals("晴天", payload.get("songName"));
        assertEquals("周杰伦", payload.get("artist"));
        assertEquals("叶惠美", payload.get("album"));
        assertEquals("http://cover/1.jpg", payload.get("coverUrl"));
        assertEquals(269, payload.get("duration"));
        assertEquals(47, payload.get("progress"));
        assertEquals(true, payload.get("isPlaying"));
        assertEquals("", payload.get("lyric"));

        // 开启歌词后应立即重新广播并携带歌词
        musicService.setLyricsEnabled(true);
        verify(broadcaster, times(3)).broadcast(eq("MUSIC_UPDATE"), captor.capture());
        assertEquals("故事的小黄花", captor.getValue().get("lyric"));
    }

    @Test
    @DisplayName("手动推送测试歌曲广播完整字段，且不会被空轮询立即覆盖")
    void pushTestTrackBroadcastsRequiredFieldsAndSurvivesEmptyPolls() {
        musicService.setLyricsEnabled(true);
        musicService.pushTestTrack(
                "海阔天空", "Beyond", "乐与怒",
                "http://p1.music.126.net/test.jpg", 325, 112, true,
                "原谅我这一生不羁放纵爱自由"
        );

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(broadcaster, times(1)).broadcast(eq("MUSIC_UPDATE"), captor.capture());

        Map<String, Object> data = captor.getValue();
        assertEquals("海阔天空", data.get("songName"));
        assertEquals("Beyond", data.get("artist"));
        assertEquals("乐与怒", data.get("album"));
        assertEquals("http://p1.music.126.net/test.jpg", data.get("coverUrl"));
        assertEquals(325, data.get("duration"));
        assertEquals(112, data.get("progress"));
        assertEquals(true, data.get("isPlaying"));
        assertEquals("原谅我这一生不羁放纵爱自由", data.get("lyric"));

        // 未打开网易云音乐时执行空轮询，不应冲掉手动推送的预览歌曲
        simulatedWindowTitle.set(null);
        musicService.pollOnce();
        assertTrue(musicService.getCurrentTrack().isPlaying());
        assertEquals("海阔天空", musicService.getCurrentTrack().songName());
        verify(broadcaster, times(1)).broadcast(eq("MUSIC_UPDATE"), any(Map.class));
    }

    @Test
    @DisplayName("模式 B 本地 API JSON 解析兼容标准格式与嵌套网易云结构（毫秒自动转秒）")
    void httpClientParsesStandardAndNestedLocalApiJson() {
        HttpNeteaseMetadataClient client = new HttpNeteaseMetadataClient(new ObjectMapper());

        String nestedJson = """
                {
                  "code": 200,
                  "data": {
                    "playing": true,
                    "progressMs": 65400,
                    "song": {
                      "id": 186016,
                      "name": "晴天",
                      "dt": 269000,
                      "ar": [{"name": "周杰伦"}],
                      "al": {
                        "name": "叶惠美",
                        "picUrl": "http://p1.music.126.net/yehuimei.jpg"
                      }
                    }
                  }
                }
                """;
        Optional<LocalPlaybackSnapshot> parsed = client.parseLocalPlaybackJson(nestedJson);
        assertTrue(parsed.isPresent());
        LocalPlaybackSnapshot snap = parsed.get();
        assertEquals("186016", snap.songId());
        assertEquals("晴天", snap.songName());
        assertEquals("周杰伦", snap.artist());
        assertEquals("叶惠美", snap.album());
        assertEquals("http://p1.music.126.net/yehuimei.jpg", snap.coverUrl());
        assertEquals(269, snap.duration());
        assertEquals(65, snap.progress());
        assertTrue(snap.isPlaying());
    }

    @Test
    @DisplayName("LRC 解析与监听模式/API 地址参数校验")
    void lrcParserAndConfigValidationWork() {
        String lrc = "[00:10.00]第一句\n[00:20.50]第二句\n[01:00.00]第三句";
        assertEquals("第一句", LrcParser.resolveLineAt(lrc, 12));
        assertEquals("第二句", LrcParser.resolveLineAt(lrc, 25));
        assertEquals("第三句", LrcParser.resolveLineAt(lrc, 70));

        assertEquals(ListenerMode.MODE_A, ListenerMode.from("A"));
        assertEquals(ListenerMode.MODE_A, ListenerMode.from("MODE_A"));
        assertEquals(ListenerMode.MODE_B, ListenerMode.from("B"));
        assertEquals(ListenerMode.MODE_B, ListenerMode.from("MODE_B"));
        assertThrows(IllegalArgumentException.class, () -> ListenerMode.from("MODE_C"));
        assertThrows(IllegalArgumentException.class, () -> musicService.setLocalApiUrl("ftp://invalid"));
        assertThrows(IllegalArgumentException.class, () -> musicService.setPollIntervalMillis(100));
    }

    private static final class MutableClock extends Clock {
        private long millis;

        private MutableClock(long initialMillis) {
            this.millis = initialMillis;
        }

        void advanceMillis(long delta) {
            this.millis += delta;
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }
    }
}
