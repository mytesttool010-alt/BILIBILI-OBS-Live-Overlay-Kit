import type { ObsConfigSnapshot } from './types';

export type FetchLike = (
  input: string | URL | Request,
  init?: RequestInit
) => Promise<Response>;

export interface ObsClientOptions {
  baseUrl?: string;
  fetchImpl?: FetchLike;
  timeoutMs?: number;
}

const SENSITIVE_KEYS = new Set([
  'cookie',
  'rawcookie',
  'sessdata',
  'bili_jct',
  'buvid3',
  'dedeuserid',
  'apikey',
  'api_key',
  'authorization',
]);

export function sanitizeSnapshotData<T>(value: T): T {
  if (Array.isArray(value)) {
    return value.map((item) => sanitizeSnapshotData(item)) as unknown as T;
  }
  if (value && typeof value === 'object') {
    const out: Record<string, unknown> = {};
    for (const [key, val] of Object.entries(value as Record<string, unknown>)) {
      if (SENSITIVE_KEYS.has(key.toLowerCase())) {
        continue;
      }
      out[key] = sanitizeSnapshotData(val);
    }
    return out as T;
  }
  return value;
}

export class ObsBackendClient {
  readonly baseUrl: string;
  private readonly fetchImpl: FetchLike;
  private readonly timeoutMs: number;

  constructor(options: ObsClientOptions = {}) {
    const raw =
      options.baseUrl?.trim() ||
      process.env.OBS_BACKEND_URL?.trim() ||
      'http://localhost:8080';
    this.baseUrl = raw.replace(/\/+$/, '');
    this.fetchImpl = options.fetchImpl ?? fetch;
    this.timeoutMs = options.timeoutMs ?? 8000;
  }

  private async request<T = Record<string, unknown>>(
    method: 'GET' | 'POST' | 'DELETE',
    path: string,
    body?: Record<string, unknown>
  ): Promise<T> {
    const url = `${this.baseUrl}${path.startsWith('/') ? path : `/${path}`}`;
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), this.timeoutMs);

    try {
      const init: RequestInit = {
        method,
        signal: controller.signal,
        headers: {
          Accept: 'application/json',
          ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
        },
        ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
      };

      const res = await this.fetchImpl(url, init);
      const text = await res.text();
      let parsed: unknown = {};
      if (text) {
        try {
          parsed = JSON.parse(text);
        } catch {
          parsed = { raw: text };
        }
      }

      if (!res.ok) {
        const errMsg =
          typeof parsed === 'object' &&
          parsed !== null &&
          'error' in parsed &&
          typeof (parsed as { error?: unknown }).error === 'string'
            ? (parsed as { error: string }).error
            : `HTTP ${res.status} ${res.statusText}`;
        throw new Error(`OBS Backend ${method} ${path} failed: ${errMsg}`);
      }

      return parsed as T;
    } catch (error) {
      if (error instanceof Error && error.name === 'AbortError') {
        throw new Error(
          `OBS Backend ${method} ${path} timed out after ${this.timeoutMs}ms (${this.baseUrl})`
        );
      }
      throw error;
    } finally {
      clearTimeout(timer);
    }
  }

  // ==================== Overlay ====================

  getOverlayStatus() {
    return this.request<Record<string, unknown>>('GET', '/api/overlay/status');
  }

  scanPkAssets() {
    return this.request<Record<string, unknown>>('GET', '/api/overlay/pk-assets');
  }

  updateOverlayConfig(body: Record<string, unknown>) {
    return this.request<Record<string, unknown>>('POST', '/api/overlay/config', body);
  }

  // ==================== Timer ====================

  getTimerStatus() {
    return this.request<Record<string, unknown>>('GET', '/api/timer/status');
  }

  setTimerMode(mode: 'COUNTDOWN' | 'COUNTUP') {
    return this.request<Record<string, unknown>>('POST', '/api/timer/mode', { mode });
  }

  setTimerTime(seconds: number) {
    return this.request<Record<string, unknown>>('POST', '/api/timer/time', { seconds });
  }

  startTimer() {
    return this.request<Record<string, unknown>>('POST', '/api/timer/start', {});
  }

  pauseTimer() {
    return this.request<Record<string, unknown>>('POST', '/api/timer/pause', {});
  }

  resetTimer() {
    return this.request<Record<string, unknown>>('POST', '/api/timer/reset', {});
  }

  adjustTimer(delta: number) {
    return this.request<Record<string, unknown>>('POST', '/api/timer/adjust', { delta });
  }

  configureClock(body: {
    timeZone?: string;
    format?: string;
  }) {
    return this.request<Record<string, unknown>>('POST', '/api/timer/clock', body);
  }

  // ==================== PK ====================

  getPkStatus() {
    return this.request<Record<string, unknown>>('GET', '/api/pk/status');
  }

  configurePk(body: {
    keywordA?: string;
    keywordB?: string;
    windowSeconds?: number;
    thresholdHigh?: number;
    thresholdLow?: number;
    mode?: 'WINDOW' | 'CUMULATIVE';
  }) {
    return this.request<Record<string, unknown>>('POST', '/api/pk/configure', body);
  }

  resetPk() {
    return this.request<Record<string, unknown>>('POST', '/api/pk/reset', {});
  }

  stopPk() {
    return this.request<Record<string, unknown>>('POST', '/api/pk/stop', {});
  }

  simulatePkState(state: number) {
    return this.request<Record<string, unknown>>('POST', '/api/pk/simulate', { state });
  }

  injectPkDanmaku(body: {
    text: string;
    username?: string;
    userId?: string;
    badgeName?: string;
    badgeLevel?: number;
  }) {
    return this.request<Record<string, unknown>>('POST', '/api/pk/danmaku', body);
  }

  // ==================== Danmaku ====================

  getDanmakuStatus() {
    return this.request<Record<string, unknown>>('GET', '/api/danmaku/status');
  }

  connectDanmaku(body: { platform?: string; roomId?: string; cookie?: string }) {
    return this.request<Record<string, unknown>>('POST', '/api/danmaku/connect', body);
  }

  disconnectDanmaku() {
    return this.request<Record<string, unknown>>('POST', '/api/danmaku/disconnect', {});
  }

  updateDanmakuFilters(body: {
    blockedWords?: string[];
    filterSpam?: boolean;
    spamWindowMillis?: number;
    spamMaxMessages?: number;
    minimumBadgeEnabled?: boolean;
    minimumBadgeLevel?: number;
  }) {
    return this.request<Record<string, unknown>>('POST', '/api/danmaku/filters', body);
  }

  addBlockedWord(word: string) {
    return this.request<Record<string, unknown>>('POST', '/api/danmaku/blocked-words', {
      word,
    });
  }

  removeBlockedWord(word: string) {
    return this.request<Record<string, unknown>>(
      'POST',
      '/api/danmaku/blocked-words/remove',
      { word }
    );
  }

  updateDanmakuLinkage(body: {
    pkForwardingEnabled?: boolean;
    timerLinkageEnabled?: boolean;
    giftTimerDeltaSeconds?: number;
    keywordTimerRules?: Record<string, number>;
  }) {
    return this.request<Record<string, unknown>>('POST', '/api/danmaku/linkage', body);
  }

  sendMockDanmaku(body: {
    userId?: string;
    username?: string;
    userAvatar?: string;
    content?: string;
    badgeName?: string;
    badgeLevel?: number;
    isGift?: boolean;
    random?: boolean;
  }) {
    return this.request<Record<string, unknown>>('POST', '/api/danmaku/mock', body);
  }

  toggleMockStream(body: { enabled: boolean; intervalMillis?: number }) {
    return this.request<Record<string, unknown>>('POST', '/api/danmaku/mock/stream', body);
  }

  // ==================== Music ====================

  getMusicStatus() {
    return this.request<Record<string, unknown>>('GET', '/api/music/status');
  }

  setMusicMode(mode: 'MODE_A' | 'MODE_B') {
    return this.request<Record<string, unknown>>('POST', '/api/music/mode', { mode });
  }

  setMusicApiUrl(localApiUrl: string) {
    return this.request<Record<string, unknown>>('POST', '/api/music/api-url', {
      localApiUrl,
    });
  }

  setMusicLyrics(enabled: boolean) {
    return this.request<Record<string, unknown>>('POST', '/api/music/lyrics', {
      enabled,
    });
  }

  configureMusic(body: {
    listenerMode?: 'MODE_A' | 'MODE_B';
    localApiUrl?: string;
    lyricsEnabled?: boolean;
    pollIntervalMillis?: number;
  }) {
    return this.request<Record<string, unknown>>('POST', '/api/music/config', body);
  }

  pushTestTrack(body: {
    songName?: string;
    artist?: string;
    album?: string;
    coverUrl?: string;
    duration?: number;
    progress?: number;
    isPlaying?: boolean;
    lyric?: string;
  }) {
    return this.request<Record<string, unknown>>('POST', '/api/music/test', body);
  }

  pollMusicNow() {
    return this.request<Record<string, unknown>>('POST', '/api/music/poll', {});
  }

  clearMusicCache() {
    return this.request<Record<string, unknown>>('POST', '/api/music/cache/clear', {});
  }

  // ==================== Aggregated Helpers ====================

  async getAllStatus() {
    const [overlay, timer, pk, danmaku, music] = await Promise.all([
      this.getOverlayStatus(),
      this.getTimerStatus(),
      this.getPkStatus(),
      this.getDanmakuStatus(),
      this.getMusicStatus(),
    ]);
    return { overlay, timer, pk, danmaku, music };
  }

  async captureSanitizedSnapshot(): Promise<ObsConfigSnapshot> {
    const all = await this.getAllStatus();
    const overlayVisual =
      all.overlay && typeof all.overlay.visualConfig === 'object'
        ? (all.overlay.visualConfig as Record<string, unknown>)
        : all.overlay;

    return sanitizeSnapshotData<ObsConfigSnapshot>({
      capturedAt: new Date().toISOString(),
      overlay: overlayVisual,
      timer: {
        timerMode: all.timer.timerMode,
        targetSeconds: all.timer.targetSeconds,
        timeZone: all.timer.timeZone,
        clockFormat: all.timer.clockFormat,
      },
      pk: {
        keywordA: all.pk.keywordA,
        keywordB: all.pk.keywordB,
        mode: all.pk.mode,
        windowSeconds: all.pk.windowSeconds,
        thresholdHigh: all.pk.thresholdHigh,
        thresholdLow: all.pk.thresholdLow,
      },
      danmaku: {
        platform: all.danmaku.platform,
        roomId: all.danmaku.roomId,
        blockedWords: all.danmaku.blockedWords,
        filterSpam: all.danmaku.filterSpam,
        spamWindowMillis: all.danmaku.spamWindowMillis,
        spamMaxMessages: all.danmaku.spamMaxMessages,
        minimumBadgeEnabled: all.danmaku.minimumBadgeEnabled,
        minimumBadgeLevel: all.danmaku.minimumBadgeLevel,
        pkForwardingEnabled: all.danmaku.pkForwardingEnabled,
        timerLinkageEnabled: all.danmaku.timerLinkageEnabled,
        giftTimerDeltaSeconds: all.danmaku.giftTimerDeltaSeconds,
        keywordTimerRules: all.danmaku.keywordTimerRules,
      },
      music: {
        listenerMode: all.music.listenerMode,
        localApiUrl: all.music.localApiUrl,
        lyricsEnabled: all.music.lyricsEnabled,
        pollIntervalMillis: all.music.pollIntervalMillis,
      },
    });
  }

  async applySnapshot(snapshot: ObsConfigSnapshot): Promise<{
    appliedSections: string[];
    warnings: string[];
  }> {
    const appliedSections: string[] = [];
    const warnings: string[] = [];

    if (snapshot.overlay && Object.keys(snapshot.overlay).length > 0) {
      try {
        await this.updateOverlayConfig(snapshot.overlay);
        appliedSections.push('overlay');
      } catch (err) {
        warnings.push(`overlay: ${err instanceof Error ? err.message : String(err)}`);
      }
    }

    if (snapshot.timer && Object.keys(snapshot.timer).length > 0) {
      try {
        const t = snapshot.timer;
        if (t.timerMode === 'COUNTDOWN' || t.timerMode === 'COUNTUP') {
          await this.setTimerMode(t.timerMode);
        }
        if (typeof t.targetSeconds === 'number' && t.targetSeconds >= 0) {
          await this.setTimerTime(t.targetSeconds);
        }
        await this.configureClock({
          timeZone: typeof t.timeZone === 'string' ? t.timeZone : undefined,
          format: typeof t.clockFormat === 'string' ? t.clockFormat : undefined,
        });
        appliedSections.push('timer');
      } catch (err) {
        warnings.push(`timer: ${err instanceof Error ? err.message : String(err)}`);
      }
    }

    if (snapshot.pk && Object.keys(snapshot.pk).length > 0) {
      try {
        const p = snapshot.pk;
        await this.configurePk({
          keywordA: typeof p.keywordA === 'string' ? p.keywordA : undefined,
          keywordB: typeof p.keywordB === 'string' ? p.keywordB : undefined,
          windowSeconds:
            typeof p.windowSeconds === 'number' ? p.windowSeconds : undefined,
          thresholdHigh:
            typeof p.thresholdHigh === 'number' ? p.thresholdHigh : undefined,
          thresholdLow:
            typeof p.thresholdLow === 'number' ? p.thresholdLow : undefined,
          mode:
            p.mode === 'WINDOW' || p.mode === 'CUMULATIVE' ? p.mode : undefined,
        });
        appliedSections.push('pk');
      } catch (err) {
        warnings.push(`pk: ${err instanceof Error ? err.message : String(err)}`);
      }
    }

    if (snapshot.danmaku && Object.keys(snapshot.danmaku).length > 0) {
      try {
        const d = snapshot.danmaku;
        await this.updateDanmakuFilters({
          blockedWords: Array.isArray(d.blockedWords)
            ? d.blockedWords.map(String)
            : undefined,
          filterSpam: typeof d.filterSpam === 'boolean' ? d.filterSpam : undefined,
          spamWindowMillis:
            typeof d.spamWindowMillis === 'number' ? d.spamWindowMillis : undefined,
          spamMaxMessages:
            typeof d.spamMaxMessages === 'number' ? d.spamMaxMessages : undefined,
          minimumBadgeEnabled:
            typeof d.minimumBadgeEnabled === 'boolean'
              ? d.minimumBadgeEnabled
              : undefined,
          minimumBadgeLevel:
            typeof d.minimumBadgeLevel === 'number' ? d.minimumBadgeLevel : undefined,
        });
        await this.updateDanmakuLinkage({
          pkForwardingEnabled:
            typeof d.pkForwardingEnabled === 'boolean'
              ? d.pkForwardingEnabled
              : undefined,
          timerLinkageEnabled:
            typeof d.timerLinkageEnabled === 'boolean'
              ? d.timerLinkageEnabled
              : undefined,
          giftTimerDeltaSeconds:
            typeof d.giftTimerDeltaSeconds === 'number'
              ? d.giftTimerDeltaSeconds
              : undefined,
          keywordTimerRules:
            d.keywordTimerRules && typeof d.keywordTimerRules === 'object'
              ? (d.keywordTimerRules as Record<string, number>)
              : undefined,
        });
        appliedSections.push('danmaku');
      } catch (err) {
        warnings.push(`danmaku: ${err instanceof Error ? err.message : String(err)}`);
      }
    }

    if (snapshot.music && Object.keys(snapshot.music).length > 0) {
      try {
        const m = snapshot.music;
        await this.configureMusic({
          listenerMode:
            m.listenerMode === 'MODE_A' || m.listenerMode === 'MODE_B'
              ? m.listenerMode
              : undefined,
          localApiUrl:
            typeof m.localApiUrl === 'string' && m.localApiUrl.trim()
              ? m.localApiUrl
              : undefined,
          lyricsEnabled:
            typeof m.lyricsEnabled === 'boolean' ? m.lyricsEnabled : undefined,
          pollIntervalMillis:
            typeof m.pollIntervalMillis === 'number'
              ? m.pollIntervalMillis
              : undefined,
        });
        appliedSections.push('music');
      } catch (err) {
        warnings.push(`music: ${err instanceof Error ? err.message : String(err)}`);
      }
    }

    return { appliedSections, warnings };
  }
}
