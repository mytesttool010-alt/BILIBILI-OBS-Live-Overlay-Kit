/**
 * OBS Overlay 前端主入口与模块路由器（js/overlay-app.js）
 *
 * - 解析 URL 参数 ?modules=all | timer | danmaku | pk | music（支持逗号多选）
 * - 仅挂载并激活指定模块及其 WebSocket 事件订阅
 * - 同步支持 URL 可选外观参数与 Admin Dock（localStorage / OVERLAY_CONFIG）实时联动
 */
import { OverlayWebSocketClient } from './ws-client.js';
import { TimerWidget } from './widgets/timer-widget.js';
import { DanmakuWidget } from './widgets/danmaku-widget.js';
import { PkWidget } from './widgets/pk-widget.js';
import { MusicWidget } from './widgets/music-widget.js';

const ALL_MODULES = ['timer', 'danmaku', 'pk', 'music'];
const OVERLAY_PREFS_STORAGE_KEY = 'obs_overlay_visual_prefs';

function normalizeOverlayStyle(raw) {
  if (!raw) {
    return null;
  }
  const normalized = String(raw).trim().toLowerCase();
  if (normalized === 'minimal' || normalized === 'default') {
    return normalized;
  }
  return null;
}

function parseRequestedModules(searchParams) {
  const raw = (searchParams.get('modules') || 'all').trim().toLowerCase();
  if (!raw || raw === 'all') {
    return new Set(ALL_MODULES);
  }
  const active = new Set();
  for (const token of raw.split(',')) {
    const key = token.trim();
    if (key === 'all') {
      return new Set(ALL_MODULES);
    }
    if (ALL_MODULES.includes(key)) {
      active.add(key);
    }
  }
  return active.size > 0 ? active : new Set(ALL_MODULES);
}

function readStoredPrefs() {
  try {
    const raw = window.localStorage.getItem(OVERLAY_PREFS_STORAGE_KEY);
    return raw ? JSON.parse(raw) : {};
  } catch (_) {
    return {};
  }
}

function createSlot(root, moduleKey) {
  const slot = document.createElement('div');
  slot.className = `overlay-slot overlay-slot--${moduleKey}`;
  slot.dataset.module = moduleKey;
  root.appendChild(slot);
  return slot;
}

async function fetchJsonSafe(path) {
  try {
    const res = await fetch(path, { cache: 'no-store' });
    if (!res.ok) {
      return null;
    }
    return await res.json();
  } catch (_) {
    return null;
  }
}

function bootstrapOverlay() {
  const root = document.getElementById('overlay-root');
  if (!root) {
    return;
  }

  const params = new URLSearchParams(window.location.search);
  const stored = readStoredPrefs();
  const activeModules = parseRequestedModules(params);
  const debugMode = params.get('debug') === 'true';
  // URL 参数 ?style=minimal|default 优先级高于全局配置
  const urlStyleParam = normalizeOverlayStyle(params.get('style'));

  const applyOverlayStyle = (nextStyle) => {
    const resolved = normalizeOverlayStyle(nextStyle) || 'default';
    const isMinimal = resolved === 'minimal';
    root.classList.toggle('is-minimal', isMinimal);
    root.dataset.style = resolved;
    document.body.classList.toggle('is-minimal', isMinimal);
    document.body.dataset.style = resolved;
  };

  applyOverlayStyle(urlStyleParam || stored.overlayStyle || 'default');

  root.classList.toggle('layout-single', activeModules.size === 1);
  root.classList.toggle('layout-multi', activeModules.size > 1);
  root.classList.toggle('is-pk-fullscreen', activeModules.size === 1 && activeModules.has('pk'));

  const widgets = {};

  if (activeModules.has('timer')) {
    const soundParam = params.get('sound');
    const soundEnabled = soundParam !== null ? soundParam !== 'false' : (stored.timerSound !== false);
    widgets.timer = new TimerWidget(createSlot(root, 'timer'), { soundEnabled });
  }

  if (activeModules.has('danmaku')) {
    const theme = params.get('theme') || stored.danmakuTheme || 'neon';
    const mode = params.get('danmakuMode') || stored.danmakuMode || 'wall';
    widgets.danmaku = new DanmakuWidget(createSlot(root, 'danmaku'), { theme, mode });
  }

  if (activeModules.has('pk')) {
    const animMode = params.get('pkAnim') || stored.pkAnimMode || 'css';
    const fps = Number(params.get('pkFps') || stored.pkFps || 12);
    const statsDisplayMode = params.get('pkStats') || stored.pkStatsDisplayMode || 'bar';
    const stageFit = params.get('pkFit') || stored.pkStageFit || 'cover';
    widgets.pk = new PkWidget(createSlot(root, 'pk'), {
      debugMode,
      animMode,
      statsDisplayMode,
      stageFit,
      voteConfig: stored.pkVoteConfig,
      animConfig: {
        fps,
        urls: stored.pkLottieUrls,
        sources: stored.pkFrameSources
      }
    });
  }

  if (activeModules.has('music')) {
    widgets.music = new MusicWidget(createSlot(root, 'music'));
  }

  const hydrateInitialState = async () => {
    const tasks = [];
    tasks.push(
      fetchJsonSafe('/api/overlay/status').then((data) => {
        if (!data || !data.visualConfig) {
          return;
        }
        const cfg = { ...data.visualConfig };
        // URL 参数显式指定的选项优先于全局配置
        if (urlStyleParam) delete cfg.overlayStyle;
        if (params.get('theme')) delete cfg.danmakuTheme;
        if (params.get('danmakuMode')) delete cfg.danmakuMode;
        if (params.get('pkAnim')) delete cfg.pkAnimMode;
        if (params.get('pkFps')) delete cfg.pkFps;
        if (params.get('pkStats')) delete cfg.pkStatsDisplayMode;
        if (params.get('pkFit')) delete cfg.pkStageFit;
        if (params.get('sound') !== null) delete cfg.timerSound;
        applyVisualConfig(cfg);
      })
    );
    if (widgets.timer) {
      tasks.push(fetchJsonSafe('/api/timer/status').then((data) => data && widgets.timer.update(data)));
    }
    if (widgets.pk) {
      tasks.push(fetchJsonSafe('/api/pk/status').then((data) => data && widgets.pk.update(data)));
    }
    if (widgets.music) {
      tasks.push(fetchJsonSafe('/api/music/status').then((data) => data && widgets.music.update(data)));
    }
    await Promise.allSettled(tasks);
  };

  const applyVisualConfig = (cfg) => {
    if (!cfg || typeof cfg !== 'object') {
      return;
    }
    if (cfg.overlayStyle && !urlStyleParam) {
      applyOverlayStyle(cfg.overlayStyle);
    }
    if (widgets.danmaku) {
      if (cfg.danmakuTheme) {
        widgets.danmaku.setTheme(cfg.danmakuTheme);
      }
      if (cfg.danmakuMode) {
        widgets.danmaku.setMode(cfg.danmakuMode);
      }
    }
    if (widgets.pk) {
      if (cfg.pkStatsDisplayMode && !params.get('pkStats')) {
        widgets.pk.setStatsDisplayMode(cfg.pkStatsDisplayMode);
      }
      if (cfg.pkStageFit && !params.get('pkFit')) {
        widgets.pk.setStageFit(cfg.pkStageFit);
      }
      if (cfg.pkVoteConfig && typeof cfg.pkVoteConfig === 'object') {
        widgets.pk.setVoteConfig(cfg.pkVoteConfig);
      }
      if (cfg.pkAnimMode || cfg.pkFps !== undefined || cfg.pkLottieUrls || cfg.pkFrameSources) {
        const nextMode = cfg.pkAnimMode || widgets.pk.animMode;
        const prevCfg = widgets.pk.animConfig || {};
        widgets.pk.setAnimationMode(nextMode, {
          fps: cfg.pkFps ?? prevCfg.fps,
          urls: cfg.pkLottieUrls !== undefined ? cfg.pkLottieUrls : prevCfg.urls,
          sources: cfg.pkFrameSources !== undefined ? cfg.pkFrameSources : prevCfg.sources
        });
      }
    }
    if (widgets.timer && typeof cfg.timerSound === 'boolean') {
      widgets.timer.setSoundEnabled(cfg.timerSound);
    }
  };

  const wsClient = new OverlayWebSocketClient({
    debugMode,
    onConnected: () => {
      hydrateInitialState();
    }
  });

  if (widgets.timer) {
    wsClient.on('TIMER_UPDATE', (data) => widgets.timer.update(data));
    wsClient.on('TIMER_FINISHED', (data) => widgets.timer.onTimerFinished(data));
  }
  if (widgets.danmaku) {
    wsClient.on('DANMAKU_MESSAGE', (data) => widgets.danmaku.push(data));
  }
  if (widgets.pk) {
    wsClient.on('PK_STATE_CHANGE', (data) => widgets.pk.update(data));
  }
  if (widgets.music) {
    wsClient.on('MUSIC_UPDATE', (data) => widgets.music.update(data));
  }

  // 支持通过 WebSocket 广播事件或同源 localStorage 实现 Admin Dock 动态切换主题与动画模式
  wsClient.on('OVERLAY_CONFIG', applyVisualConfig);
  window.addEventListener('storage', (event) => {
    if (event.key === OVERLAY_PREFS_STORAGE_KEY && event.newValue) {
      try {
        applyVisualConfig(JSON.parse(event.newValue));
      } catch (_) {
        // ignore invalid storage payload
      }
    }
  });

  // 暴露轻量调试句柄，便于本地控制台或 OBS 脚本快速测试
  window.__OBS_OVERLAY__ = {
    activeModules: Array.from(activeModules),
    widgets,
    wsClient,
    applyVisualConfig
  };

  hydrateInitialState();
  wsClient.connect();

  window.addEventListener('beforeunload', () => {
    wsClient.disconnect();
    Object.values(widgets).forEach((widget) => {
      if (widget && typeof widget.destroy === 'function') {
        widget.destroy();
      }
    });
  });
}

if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', bootstrapOverlay, { once: true });
} else {
  bootstrapOverlay();
}
