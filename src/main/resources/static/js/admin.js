/**
 * OBS 自定义浏览器 Dock 控制面板脚本（js/admin.js）
 *
 * 对接全部后台 REST API：
 * - /api/overlay/*  （WebSocket 在线数、前端弹幕主题与 PK 动画模式广播）
 * - /api/timer/*    （数字时钟格式、倒计时/正计时控制与快捷加减秒）
 * - /api/danmaku/*  （房间连接、屏蔽词管理、等级与防刷屏配置、Mock 弹幕/弹幕流）
 * - /api/pk/*       （关键词、高低阈值、窗口配置、重置与手动模拟 State 1~5）
 * - /api/music/*    （模式 A/B 切换、本地 API 地址、歌词开关与测试歌曲推送）
 */

const OVERLAY_PREFS_STORAGE_KEY = 'obs_overlay_visual_prefs';
const AI_ASSISTANT_URL_STORAGE_KEY = 'obs_ai_assistant_url';
const DEFAULT_AI_ASSISTANT_URL = 'http://localhost:3001';

const PK_VOTE_PRESETS = {
  standard: '{username} 投给了 {keyword}！{sideText} {customText}',
  hype: '🔥 {username} 为【{keyword}】投出 +{hits} 票！（当前 {sideCount} 票）{sideText}',
  badge: '[{badge}] {username} 支持 {keyword} · {sideText} {customText}',
  quote: '{username}：「{content}」→ {keyword} ({sideRatio})',
  minimal: '{username} +1 {keyword} {customText}'
};

const SAMPLE_TRACKS = [
  {
    songName: '海阔天空',
    artist: 'Beyond',
    album: '乐与怒',
    duration: 325,
    progress: 112,
    lyric: '原谅我这一生不羁放纵爱自由'
  },
  {
    songName: '晴天',
    artist: '周杰伦',
    album: '叶惠美',
    duration: 269,
    progress: 48,
    lyric: '故事的小黄花 从出生那年就飘着'
  },
  {
    songName: '起风了',
    artist: '买辣椒也用券',
    album: '起风了',
    duration: 325,
    progress: 86,
    lyric: '这一路上走走停停 顺着少年漂流的痕迹'
  }
];

let sampleTrackIdx = 0;
let mockStreamActive = false;
let toastTimer = null;
let latestPkState = { keywordA: 'A', keywordB: 'B' };

// PK 动画素材扫描与预览状态
let scannedPkAssets = {
  scannedDirs: [],
  lottieFiles: [],
  frameGroups: [],
  suggestedLottieUrls: {},
  suggestedFrameSources: {},
  warnings: []
};
let draftPkLottieUrls = {};
let draftPkFrameSources = {};
let pkPreviewLottie = null;
let pkPreviewRafId = null;

const $ = (id) => document.getElementById(id);

function showToast(message, isError = false) {
  const el = $('toast');
  if (!el) return;
  el.textContent = message;
  el.classList.toggle('is-error', Boolean(isError));
  el.classList.add('is-visible');
  if (toastTimer !== null) {
    window.clearTimeout(toastTimer);
  }
  toastTimer = window.setTimeout(() => {
    el.classList.remove('is-visible');
  }, 2400);
}

async function apiRequest(path, method = 'GET', body = undefined) {
  const options = {
    method,
    headers: { Accept: 'application/json' },
    cache: 'no-store'
  };
  if (body !== undefined) {
    options.headers['Content-Type'] = 'application/json';
    options.body = JSON.stringify(body);
  }
  const response = await fetch(path, options);
  const data = await response.json().catch(() => ({}));
  if (!response.ok) {
    throw new Error(data.error || `请求失败 (${response.status})`);
  }
  return data;
}

function saveLocalVisualPrefs(visualConfig) {
  try {
    const existing = JSON.parse(window.localStorage.getItem(OVERLAY_PREFS_STORAGE_KEY) || '{}');
    window.localStorage.setItem(
      OVERLAY_PREFS_STORAGE_KEY,
      JSON.stringify({ ...existing, ...visualConfig })
    );
  } catch (_) {
    // ignore storage quota errors
  }
}

/* ============================================================================
 * 标签页切换
 * ============================================================================ */

function initTabs() {
  const tabs = document.querySelectorAll('.dock-tab');
  const panels = document.querySelectorAll('.tab-panel');
  tabs.forEach((tab) => {
    tab.addEventListener('click', () => {
      const target = tab.dataset.tab;
      tabs.forEach((t) => {
        const active = t.dataset.tab === target;
        t.classList.toggle('is-active', active);
        t.setAttribute('aria-selected', String(active));
      });
      panels.forEach((panel) => {
        panel.classList.toggle('is-active', panel.dataset.panel === target);
      });
    });
  });
}

/* ============================================================================
 * 状态渲染同步
 * ============================================================================ */

function renderOverlayStatus(data, syncInputs = false) {
  if (!data) return;
  const count = Number(data.connectedClients || 0);
  $('ws-clients-count').textContent = String(count);
  $('ws-clients-pill').classList.toggle('is-online', count > 0);
  $('debug-ws-badge').textContent = `在线 ${count}`;
  $('debug-ws-badge').className = `badge ${count > 0 ? 'badge--success' : 'badge--muted'}`;

  const cfg = data.visualConfig;
  if (cfg) {
    const activeStyle = String(cfg.overlayStyle || 'default').toLowerCase();
    $('btn-style-default')?.classList.toggle('is-selected', activeStyle !== 'minimal');
    $('btn-style-minimal')?.classList.toggle('is-selected', activeStyle === 'minimal');
  }
  if (cfg && syncInputs) {
    if (cfg.danmakuTheme) $('sel-dm-theme').value = cfg.danmakuTheme;
    if (cfg.danmakuMode) $('sel-dm-mode').value = cfg.danmakuMode;
    if (cfg.pkAnimMode) $('sel-pk-anim').value = cfg.pkAnimMode;
    if (cfg.pkFps) $('input-pk-fps').value = String(cfg.pkFps);
    if (cfg.pkStatsDisplayMode) $('sel-pk-stats-mode').value = cfg.pkStatsDisplayMode;
    if (cfg.pkStageFit) $('sel-pk-stage-fit').value = cfg.pkStageFit;
    if (typeof cfg.timerSound === 'boolean') $('chk-timer-sound').checked = cfg.timerSound;
    if (cfg.pkLottieUrls && typeof cfg.pkLottieUrls === 'object') {
      draftPkLottieUrls = { ...cfg.pkLottieUrls };
    }
    if (cfg.pkFrameSources && typeof cfg.pkFrameSources === 'object') {
      draftPkFrameSources = { ...cfg.pkFrameSources };
    }
    if (cfg.pkVoteConfig && typeof cfg.pkVoteConfig === 'object') {
      syncVoteConfigInputs(cfg.pkVoteConfig);
    }
    renderPkStateMapping();
  }
}

function syncClockFormatSelect(clockFormat) {
  const sel = $('sel-clock-format');
  if (!sel || !clockFormat) return;
  const normalized = String(clockFormat).trim();
  if (!normalized) return;

  const existing = Array.from(sel.options).find((opt) => opt.value === normalized);
  if (existing) {
    sel.value = normalized;
    return;
  }

  let customOpt = sel.querySelector('option[data-custom-clock-format="true"]');
  if (!customOpt) {
    customOpt = document.createElement('option');
    customOpt.dataset.customClockFormat = 'true';
    sel.appendChild(customOpt);
  }
  customOpt.value = normalized;
  customOpt.textContent = `${normalized}（自定义格式）`;
  sel.value = normalized;
}

function renderTimerStatus(data, syncInputs = false) {
  if (!data) return;
  $('timer-preview-digits').textContent = data.formattedTimer || '00:00:00';
  $('timer-preview-clock').textContent = data.sysTime || '--:--:--';
  const mode = String(data.timerMode || 'COUNTDOWN').toUpperCase();
  $('timer-preview-mode').textContent = mode;

  const running = Boolean(data.isRunning);
  const badge = $('timer-running-badge');
  badge.textContent = running ? '运行中' : '已暂停';
  badge.className = `badge ${running ? 'badge--success' : 'badge--muted'}`;

  $('btn-mode-countdown').classList.toggle('is-selected', mode === 'COUNTDOWN');
  $('btn-mode-countup').classList.toggle('is-selected', mode === 'COUNTUP');

  if (syncInputs) {
    const targetSec = Math.max(0, Number(data.targetSeconds ?? data.remainingSeconds ?? 0));
    $('input-timer-min').value = String(Math.floor(targetSec / 60));
    $('input-timer-sec').value = String(targetSec % 60);
    if (data.clockFormat) syncClockFormatSelect(data.clockFormat);
    if (data.timeZone) $('input-clock-tz').value = data.timeZone;
  }
}

function renderDanmakuStatus(data, syncInputs = false) {
  if (!data) return;
  const connected = Boolean(data.connected);
  const connecting = Boolean(data.connecting);
  const displayRoom = data.realRoomId || data.roomId || '';
  const badge = $('dm-conn-badge');
  if (connected) {
    badge.textContent = `已连 ${data.platform}/${displayRoom}`;
    badge.className = 'badge badge--success';
  } else if (connecting) {
    badge.textContent = '连接/重连中…';
    badge.className = 'badge badge--info';
  } else if (data.lastError) {
    badge.textContent = '连接失败';
    badge.className = 'badge badge--danger';
  } else {
    badge.textContent = '未连接';
    badge.className = 'badge badge--muted';
  }

  // 真实房间号展示（短号解析结果或当前连接房间号）
  const realRoomLine = $('dm-real-room-line');
  if (realRoomLine) {
    if (data.realRoomId) {
      realRoomLine.hidden = false;
      realRoomLine.textContent =
        data.roomId && data.realRoomId !== data.roomId
          ? `真实房间号: ${data.realRoomId}（原短号 ${data.roomId}）`
          : `真实房间号: ${data.realRoomId}`;
    } else {
      realRoomLine.hidden = true;
    }
  }

  // 脱敏凭证状态展示（绝不回显明文 Cookie）
  const cookiePill = $('dm-cookie-status');
  if (cookiePill) {
    const hasCookie = Boolean(data.hasCookie);
    cookiePill.textContent = data.cookieHint || (hasCookie ? '已配置' : '未配置');
    cookiePill.classList.toggle('is-configured', hasCookie);
  }

  // 最近一次连接报错诊断框
  const errorBox = $('dm-error-box');
  if (errorBox) {
    const errText = (data.lastError || '').trim();
    if (errText && !connected) {
      errorBox.hidden = false;
      errorBox.textContent = `连接异常：${errText}`;
    } else {
      errorBox.hidden = true;
      errorBox.textContent = '';
    }
  }

  const stats = data.stats || {};
  const filteredTotal =
    Number(stats.filteredBlockedWord || 0) +
    Number(stats.filteredSpam || 0) +
    Number(stats.filteredBadge || 0);
  $('dm-stats-line').textContent =
    `接收 ${stats.received || 0} · 广播 ${stats.broadcast || 0} · 拦截 ${filteredTotal}`;

  mockStreamActive = Boolean(data.mockStreamRunning);
  $('btn-mock-stream').textContent = mockStreamActive ? '停止自动弹幕流' : '开启自动弹幕流';
  $('btn-mock-stream').classList.toggle('btn--danger', mockStreamActive);
  $('btn-mock-stream').classList.toggle('btn--ghost', !mockStreamActive);

  renderBlockedWordTags(data.blockedWords || []);

  if (syncInputs) {
    if (data.platform) $('sel-dm-platform').value = data.platform;
    $('input-dm-room').value = data.roomId || '';
    if (typeof data.filterSpam === 'boolean') $('chk-dm-spam').checked = data.filterSpam;
    if (typeof data.minimumBadgeEnabled === 'boolean') $('chk-dm-badge-en').checked = data.minimumBadgeEnabled;
    if (data.minimumBadgeLevel !== undefined) $('input-dm-badge-lvl').value = String(data.minimumBadgeLevel);
    if (data.giftTimerDeltaSeconds !== undefined) $('input-dm-gift-delta').value = String(data.giftTimerDeltaSeconds);
  }
}

function renderBlockedWordTags(words) {
  const container = $('blocked-words-list');
  container.innerHTML = '';
  if (!words.length) {
    const empty = document.createElement('span');
    empty.className = 'meta-line';
    empty.textContent = '暂无屏蔽词';
    container.appendChild(empty);
    return;
  }
  words.forEach((word) => {
    const tag = document.createElement('span');
    tag.className = 'tag';
    const text = document.createElement('span');
    text.textContent = word;
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.textContent = '×';
    btn.title = `移除 ${word}`;
    btn.addEventListener('click', async () => {
      try {
        const res = await apiRequest('/api/danmaku/blocked-words/remove', 'POST', { word });
        renderDanmakuStatus(res);
        showToast(`已移除屏蔽词：${word}`);
      } catch (err) {
        showToast(err.message, true);
      }
    });
    tag.appendChild(text);
    tag.appendChild(btn);
    container.appendChild(tag);
  });
}

function renderPkStatus(data, syncInputs = false) {
  if (!data) return;
  latestPkState = data;
  $('pk-preview-kwa').textContent = data.keywordA || 'A';
  $('pk-preview-kwb').textContent = data.keywordB || 'B';
  $('pk-preview-cnta').textContent = String(data.countA ?? 0);
  $('pk-preview-cntb').textContent = String(data.countB ?? 0);
  $('pk-state-badge').textContent = `State ${data.currentState ?? 3}`;

  if (syncInputs) {
    $('input-pk-kwa').value = data.keywordA || 'A';
    $('input-pk-kwb').value = data.keywordB || 'B';
    $('input-pk-high').value = String(data.thresholdHigh ?? 10);
    $('input-pk-low').value = String(data.thresholdLow ?? 2);
    $('sel-pk-mode').value = data.mode || 'WINDOW';
    $('input-pk-window').value = String(data.windowSeconds ?? 30);
  }
}

function renderMusicStatus(data, syncInputs = false) {
  if (!data) return;
  const playing = Boolean(data.isPlaying);
  const badge = $('music-playing-badge');
  badge.textContent = playing ? '播放中' : '未播放/暂停';
  badge.className = `badge ${playing ? 'badge--success' : 'badge--muted'}`;

  $('music-preview-song').textContent = data.songName || '暂无播放歌曲';
  $('music-preview-artist').textContent = data.songName
    ? `${data.artist || '未知歌手'}${data.album ? ` · ${data.album}` : ''} (${formatSec(data.progress)}/${formatSec(data.duration)})`
    : '--';
  $('music-preview-lyric').textContent = data.lyric || '';

  const mode = String(data.listenerMode || 'MODE_A').toUpperCase();
  $('btn-music-mode-a').classList.toggle('is-selected', mode === 'MODE_A');
  $('btn-music-mode-b').classList.toggle('is-selected', mode === 'MODE_B');

  if (syncInputs) {
    if (data.localApiUrl) $('input-music-url').value = data.localApiUrl;
    if (typeof data.lyricsEnabled === 'boolean') $('chk-music-lyrics').checked = data.lyricsEnabled;
  }
}

function formatSec(sec) {
  const s = Math.max(0, Math.floor(Number(sec) || 0));
  return `${String(Math.floor(s / 60)).padStart(2, '0')}:${String(s % 60).padStart(2, '0')}`;
}

async function refreshAll(syncInputs = false) {
  const results = await Promise.allSettled([
    apiRequest('/api/overlay/status'),
    apiRequest('/api/timer/status'),
    apiRequest('/api/danmaku/status'),
    apiRequest('/api/pk/status'),
    apiRequest('/api/music/status')
  ]);
  if (results[0].status === 'fulfilled') renderOverlayStatus(results[0].value, syncInputs);
  if (results[1].status === 'fulfilled') renderTimerStatus(results[1].value, syncInputs);
  if (results[2].status === 'fulfilled') renderDanmakuStatus(results[2].value, syncInputs);
  if (results[3].status === 'fulfilled') renderPkStatus(results[3].value, syncInputs);
  if (results[4].status === 'fulfilled') renderMusicStatus(results[4].value, syncInputs);
}

/* ============================================================================
 * PK 动画素材扫描、状态映射与实时预览
 * ============================================================================ */

function setPkAnimError(message) {
  const box = $('pk-anim-error');
  if (!box) return;
  const text = (message || '').trim();
  if (text) {
    box.hidden = false;
    box.textContent = text;
  } else {
    box.hidden = true;
    box.textContent = '';
  }
}

function stopPkPreview() {
  if (pkPreviewRafId !== null) {
    window.cancelAnimationFrame(pkPreviewRafId);
    pkPreviewRafId = null;
  }
  if (pkPreviewLottie && typeof pkPreviewLottie.destroy === 'function') {
    try {
      pkPreviewLottie.destroy();
    } catch (_) {
      // ignore teardown errors
    }
  }
  pkPreviewLottie = null;
  const stage = $('pk-preview-stage');
  if (stage) {
    stage.innerHTML = '';
  }
}

async function scanPkAssets(notifyToast = false) {
  try {
    const res = await apiRequest('/api/overlay/pk-assets');
    scannedPkAssets = {
      scannedDirs: res.scannedDirs || [],
      lottieFiles: res.lottieFiles || [],
      frameGroups: res.frameGroups || [],
      suggestedLottieUrls: res.suggestedLottieUrls || {},
      suggestedFrameSources: res.suggestedFrameSources || {},
      warnings: res.warnings || []
    };

    const lottieCount = scannedPkAssets.lottieFiles.length;
    const groupCount = scannedPkAssets.frameGroups.length;
    const totalFrames = scannedPkAssets.frameGroups.reduce((acc, g) => acc + Number(g.count || 0), 0);

    const badge = $('pk-assets-badge');
    if (badge) {
      if (lottieCount > 0 || groupCount > 0) {
        badge.textContent = `已发现 ${lottieCount + groupCount} 项`;
        badge.className = 'badge badge--success';
      } else {
        badge.textContent = '无可用素材';
        badge.className = 'badge badge--muted';
      }
    }

    const summary = $('pk-assets-summary');
    if (summary) {
      summary.textContent = `Lottie JSON: ${lottieCount} 个 · 序列帧/GIF 组: ${groupCount} 组（共 ${totalFrames} 帧）`;
    }

    const warnBox = $('pk-assets-warnings');
    if (warnBox) {
      if (scannedPkAssets.warnings.length > 0) {
        warnBox.hidden = false;
        warnBox.textContent = scannedPkAssets.warnings.join('；');
      } else {
        warnBox.hidden = true;
        warnBox.textContent = '';
      }
    }

    // 若用户尚未手动配置，自动填入扫描推荐的映射
    if (Object.keys(draftPkLottieUrls).length === 0 && Object.keys(scannedPkAssets.suggestedLottieUrls).length > 0) {
      draftPkLottieUrls = { ...scannedPkAssets.suggestedLottieUrls };
    }
    if (Object.keys(draftPkFrameSources).length === 0 && Object.keys(scannedPkAssets.suggestedFrameSources).length > 0) {
      draftPkFrameSources = { ...scannedPkAssets.suggestedFrameSources };
    }

    renderPkStateMapping();
    if (notifyToast) {
      showToast(`扫描完成：发现 ${lottieCount} 个 Lottie JSON，${groupCount} 组序列帧/GIF`);
    }
  } catch (err) {
    setPkAnimError(`扫描 assets/pk/ 失败：${err.message}`);
    if (notifyToast) {
      showToast(err.message, true);
    }
  }
}

function describeFrameSource(src) {
  if (!src) return '未配置（默认尝试 /assets/pk/state-N.gif）';
  if (typeof src === 'string') return src;
  if (Array.isArray(src)) {
    return src.length > 0 ? `PNG 序列 (${src.length} 帧): ${decodeUrlSafe(src[0])}` : '空序列';
  }
  if (typeof src === 'object' && src.pattern) {
    return `模板 (${src.count || 1} 帧): ${src.pattern}`;
  }
  return '自定义配置';
}

function decodeUrlSafe(url) {
  try {
    return decodeURIComponent(url);
  } catch (_) {
    return url;
  }
}

function findMatchingFrameGroupId(sourceVal) {
  if (!sourceVal) return '';
  for (const group of scannedPkAssets.frameGroups) {
    const groupVal = group.frames.length === 1 ? group.frames[0] : group.frames;
    if (typeof sourceVal === 'string' && group.frames.length === 1 && group.frames[0] === sourceVal) {
      return group.id;
    }
    if (
      Array.isArray(sourceVal) &&
      Array.isArray(group.frames) &&
      sourceVal.length === group.frames.length &&
      sourceVal[0] === group.frames[0]
    ) {
      return group.id;
    }
    if (JSON.stringify(sourceVal) === JSON.stringify(groupVal)) {
      return group.id;
    }
  }
  return '__custom__';
}

function renderPkStateMapping() {
  const container = $('pk-state-mapping');
  if (!container) return;
  const mode = $('sel-pk-anim').value;
  if (mode === 'css') {
    container.hidden = true;
    container.innerHTML = '';
    setPkAnimError('');
    return;
  }

  container.hidden = false;
  container.innerHTML = '';

  const stateNames = { 1: 'S1', 2: 'S2', 3: 'S3', 4: 'S4', 5: 'S5' };

  for (let s = 1; s <= 5; s += 1) {
    const key = String(s);
    const row = document.createElement('div');
    row.className = 'pk-map-row';

    const top = document.createElement('div');
    top.className = 'pk-map-row__top';

    const badge = document.createElement('span');
    badge.className = 'pk-map-row__state';
    badge.textContent = stateNames[s];
    top.appendChild(badge);

    const select = document.createElement('select');
    select.className = 'input pk-map-row__select';

    const detail = document.createElement('div');
    detail.className = 'pk-map-row__detail';

    if (mode === 'lottie') {
      const currentUrl = draftPkLottieUrls[key] || '';
      const emptyOpt = document.createElement('option');
      emptyOpt.value = '';
      emptyOpt.textContent = `-- 默认 (/assets/pk/state-${s}.json) --`;
      select.appendChild(emptyOpt);

      let matchedScanned = false;
      scannedPkAssets.lottieFiles.forEach((file) => {
        const opt = document.createElement('option');
        opt.value = file.url;
        opt.textContent = file.name;
        if (file.url === currentUrl) {
          opt.selected = true;
          matchedScanned = true;
        }
        select.appendChild(opt);
      });

      const customOpt = document.createElement('option');
      customOpt.value = '__custom__';
      customOpt.textContent = '自定义 URL 路径…';
      if (currentUrl && !matchedScanned) {
        customOpt.selected = true;
      }
      select.appendChild(customOpt);

      const customInput = document.createElement('input');
      customInput.className = 'input';
      customInput.type = 'text';
      customInput.placeholder = `/assets/pk/state-${s}.json`;
      customInput.value = currentUrl;
      customInput.hidden = !(currentUrl && !matchedScanned);

      detail.textContent = currentUrl ? decodeUrlSafe(currentUrl) : `默认：/assets/pk/state-${s}.json`;

      select.addEventListener('change', () => {
        if (select.value === '__custom__') {
          customInput.hidden = false;
          customInput.focus();
        } else {
          customInput.hidden = true;
          if (select.value) {
            draftPkLottieUrls[key] = select.value;
            customInput.value = select.value;
            detail.textContent = decodeUrlSafe(select.value);
          } else {
            delete draftPkLottieUrls[key];
            customInput.value = '';
            detail.textContent = `默认：/assets/pk/state-${s}.json`;
          }
        }
      });

      customInput.addEventListener('input', () => {
        const val = customInput.value.trim();
        if (val) {
          draftPkLottieUrls[key] = val;
          detail.textContent = decodeUrlSafe(val);
        } else {
          delete draftPkLottieUrls[key];
          detail.textContent = `默认：/assets/pk/state-${s}.json`;
        }
      });

      const previewBtn = document.createElement('button');
      previewBtn.type = 'button';
      previewBtn.className = 'btn btn--ghost btn--compact';
      previewBtn.textContent = '预览';
      previewBtn.addEventListener('click', () => {
        const target = draftPkLottieUrls[key] || `/assets/pk/state-${s}.json`;
        previewPkLottie(s, target);
      });

      top.appendChild(select);
      top.appendChild(previewBtn);
      row.appendChild(top);
      row.appendChild(customInput);
      row.appendChild(detail);
    } else {
      const currentVal = draftPkFrameSources[key];
      const matchedId = findMatchingFrameGroupId(currentVal);

      const emptyOpt = document.createElement('option');
      emptyOpt.value = '';
      emptyOpt.textContent = `-- 默认 (/assets/pk/state-${s}.gif) --`;
      select.appendChild(emptyOpt);

      scannedPkAssets.frameGroups.forEach((group) => {
        const opt = document.createElement('option');
        opt.value = group.id;
        opt.textContent = group.label;
        if (group.id === matchedId) {
          opt.selected = true;
        }
        select.appendChild(opt);
      });

      const customOpt = document.createElement('option');
      customOpt.value = '__custom__';
      customOpt.textContent = '自定义单图/GIF 路径…';
      if (matchedId === '__custom__') {
        customOpt.selected = true;
      }
      select.appendChild(customOpt);

      const customInput = document.createElement('input');
      customInput.className = 'input';
      customInput.type = 'text';
      customInput.placeholder = `/assets/pk/state-${s}.gif`;
      customInput.value = typeof currentVal === 'string' ? currentVal : '';
      customInput.hidden = matchedId !== '__custom__';

      detail.textContent = describeFrameSource(currentVal);

      select.addEventListener('change', () => {
        if (select.value === '__custom__') {
          customInput.hidden = false;
          customInput.focus();
        } else if (!select.value) {
          customInput.hidden = true;
          delete draftPkFrameSources[key];
          detail.textContent = describeFrameSource(null);
        } else {
          customInput.hidden = true;
          const group = scannedPkAssets.frameGroups.find((g) => g.id === select.value);
          if (group) {
            const val = group.frames.length === 1 ? group.frames[0] : [...group.frames];
            draftPkFrameSources[key] = val;
            detail.textContent = describeFrameSource(val);
          }
        }
      });

      customInput.addEventListener('input', () => {
        const val = customInput.value.trim();
        if (val) {
          draftPkFrameSources[key] = val;
          detail.textContent = describeFrameSource(val);
        } else {
          delete draftPkFrameSources[key];
          detail.textContent = describeFrameSource(null);
        }
      });

      const previewBtn = document.createElement('button');
      previewBtn.type = 'button';
      previewBtn.className = 'btn btn--ghost btn--compact';
      previewBtn.textContent = '预览';
      previewBtn.addEventListener('click', () => {
        const target = draftPkFrameSources[key] || `/assets/pk/state-${s}.gif`;
        previewPkFrames(s, target);
      });

      top.appendChild(select);
      top.appendChild(previewBtn);
      row.appendChild(top);
      row.appendChild(customInput);
      row.appendChild(detail);
    }

    container.appendChild(row);
  }
}

async function previewPkLottie(stateNum, url) {
  stopPkPreview();
  setPkAnimError('');
  const wrap = $('pk-preview-wrap');
  const stage = $('pk-preview-stage');
  $('pk-preview-caption').textContent = `Lottie 预览 · State ${stateNum}`;
  wrap.hidden = false;

  const lottieLib = window.lottie || window.bodymovin;
  if (!lottieLib) {
    const err = '本地 Lottie 运行时 (/js/vendor/lottie.min.js) 未加载，无法预览';
    setPkAnimError(err);
    showToast(err, true);
    return;
  }

  try {
    const response = await fetch(url, { cache: 'no-store' });
    if (!response.ok) {
      throw new Error(`HTTP ${response.status}：文件不存在或无法访问 (${decodeUrlSafe(url)})`);
    }
    const text = await response.text();
    let json;
    try {
      json = JSON.parse(text);
    } catch (parseErr) {
      throw new Error(`不是有效的 JSON 文件 (${decodeUrlSafe(url)})：${parseErr.message}`);
    }
    if (!json || typeof json !== 'object' || (!Array.isArray(json.layers) && !json.v)) {
      throw new Error(`JSON 缺少 Lottie 动画字段 layers/v (${decodeUrlSafe(url)})`);
    }
    pkPreviewLottie = lottieLib.loadAnimation({
      container: stage,
      renderer: 'svg',
      loop: true,
      autoplay: true,
      animationData: json
    });
    showToast(`State ${stateNum} Lottie 预览加载成功`);
  } catch (err) {
    wrap.hidden = true;
    const msg = `State ${stateNum} Lottie 预览失败：${err.message}`;
    setPkAnimError(msg);
    showToast(msg, true);
  }
}

function previewPkFrames(stateNum, sourceVal) {
  stopPkPreview();
  setPkAnimError('');
  const frames = typeof sourceVal === 'string'
    ? [sourceVal]
    : (Array.isArray(sourceVal) ? sourceVal : []);
  if (frames.length === 0) {
    const err = `State ${stateNum} 尚未选择有效的序列帧或 GIF`;
    setPkAnimError(err);
    showToast(err, true);
    return;
  }

  const wrap = $('pk-preview-wrap');
  const stage = $('pk-preview-stage');
  const fps = Math.max(1, Number($('input-pk-fps').value) || 12);
  $('pk-preview-caption').textContent = `序列帧预览 · State ${stateNum} (${frames.length} 帧 @ ${fps}fps)`;
  wrap.hidden = false;

  const img = document.createElement('img');
  img.alt = `State ${stateNum} 预览`;
  img.onerror = () => {
    stopPkPreview();
    wrap.hidden = true;
    const msg = `State ${stateNum} 序列帧加载失败 (404/损坏)：${decodeUrlSafe(img.src)}`;
    setPkAnimError(msg);
    showToast(msg, true);
  };
  img.src = frames[0];
  stage.appendChild(img);

  if (frames.length > 1) {
    let idx = 0;
    let lastTs = 0;
    const intervalMs = 1000 / fps;
    const step = (ts) => {
      if (!lastTs || ts - lastTs >= intervalMs) {
        idx = (idx + 1) % frames.length;
        img.src = frames[idx];
        lastTs = ts;
      }
      pkPreviewRafId = window.requestAnimationFrame(step);
    };
    pkPreviewRafId = window.requestAnimationFrame(step);
  }
}

/* ============================================================================
 * 事件绑定：各模块控制台按钮与表单
 * ============================================================================ */

function bindEvents() {
  $('btn-refresh-all').addEventListener('click', async () => {
    await refreshAll(true);
    showToast('已同步全部模块状态');
  });

  // ---- 全局输出风格切换（标准模式 / 极简模式） ----
  document.querySelectorAll('[data-overlay-style]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const style = btn.dataset.overlayStyle;
      try {
        const res = await apiRequest('/api/overlay/config', 'POST', { overlayStyle: style });
        renderOverlayStatus(res, false);
        saveLocalVisualPrefs(res.visualConfig);
        showToast(style === 'minimal' ? '已全局切换为极简输出模式' : '已全局切换为标准输出模式');
      } catch (err) {
        showToast(err.message, true);
      }
    });
  });

  // ---- 计时器控制 ----
  $('btn-timer-start').addEventListener('click', () =>
    runAction(() => apiRequest('/api/timer/start', 'POST'), renderTimerStatus, '计时器已启动'));
  $('btn-timer-pause').addEventListener('click', () =>
    runAction(() => apiRequest('/api/timer/pause', 'POST'), renderTimerStatus, '计时器已暂停'));
  $('btn-timer-reset').addEventListener('click', () =>
    runAction(() => apiRequest('/api/timer/reset', 'POST'), renderTimerStatus, '计时器已重置'));

  document.querySelectorAll('[data-timer-delta]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const delta = Number(btn.dataset.timerDelta);
      runAction(
        () => apiRequest('/api/timer/adjust', 'POST', { delta }),
        renderTimerStatus,
        `倒计时已调整 ${delta > 0 ? `+${delta}` : delta} 秒`
      );
    });
  });

  $('btn-mode-countdown').addEventListener('click', () =>
    runAction(() => apiRequest('/api/timer/mode', 'POST', { mode: 'COUNTDOWN' }), renderTimerStatus, '已切换为倒计时'));
  $('btn-mode-countup').addEventListener('click', () =>
    runAction(() => apiRequest('/api/timer/mode', 'POST', { mode: 'COUNTUP' }), renderTimerStatus, '已切换为正计时'));

  $('btn-timer-set-time').addEventListener('click', () => {
    const mins = Math.max(0, Number($('input-timer-min').value) || 0);
    const secs = Math.max(0, Number($('input-timer-sec').value) || 0);
    runAction(
      () => apiRequest('/api/timer/time', 'POST', { seconds: mins * 60 + secs }),
      renderTimerStatus,
      `目标时长已设为 ${mins} 分 ${secs} 秒`
    );
  });

  $('btn-clock-save').addEventListener('click', async () => {
    try {
      const timerData = await apiRequest('/api/timer/clock', 'POST', {
        format: $('sel-clock-format').value,
        timeZone: $('input-clock-tz').value.trim()
      });
      renderTimerStatus(timerData, true);

      const overlayData = await apiRequest('/api/overlay/config', 'POST', {
        timerSound: $('chk-timer-sound').checked
      });
      renderOverlayStatus(overlayData);
      saveLocalVisualPrefs(overlayData.visualConfig);
      showToast('时钟格式与提醒配置已保存');
    } catch (err) {
      showToast(err.message, true);
    }
  });

  // ---- 弹幕引擎控制 ----
  $('btn-dm-cookie-toggle').addEventListener('click', () => {
    const input = $('input-dm-cookie');
    input.type = input.type === 'password' ? 'text' : 'password';
  });

  $('btn-dm-cookie-save').addEventListener('click', async () => {
    const rawCookie = $('input-dm-cookie').value.trim();
    if (!rawCookie) {
      showToast('请先输入浏览器 Cookie（含 buvid3 / SESSDATA）', true);
      return;
    }
    try {
      const res = await apiRequest('/api/danmaku/credentials', 'POST', { cookie: rawCookie });
      $('input-dm-cookie').value = '';
      $('input-dm-cookie').type = 'password';
      renderDanmakuStatus(res);
      showToast(`凭证已热更新：${res.cookieHint || '已配置'}`);
    } catch (err) {
      showToast(err.message, true);
    }
  });

  $('btn-dm-cookie-clear').addEventListener('click', async () => {
    try {
      const res = await apiRequest('/api/danmaku/credentials', 'POST', { clear: true });
      $('input-dm-cookie').value = '';
      renderDanmakuStatus(res);
      showToast('已清除浏览器 Cookie 凭证');
    } catch (err) {
      showToast(err.message, true);
    }
  });

  $('btn-dm-connect').addEventListener('click', async () => {
    const rawCookie = $('input-dm-cookie').value.trim();
    const payload = {
      platform: $('sel-dm-platform').value,
      roomId: $('input-dm-room').value.trim()
    };
    if (rawCookie) {
      payload.cookie = rawCookie;
    }
    try {
      const res = await apiRequest('/api/danmaku/connect', 'POST', payload);
      if (rawCookie) {
        $('input-dm-cookie').value = '';
        $('input-dm-cookie').type = 'password';
      }
      renderDanmakuStatus(res);
      showToast('已发起直播间弹幕连接');
      // 异步握手（短号解析 / getDanmuInfo / wss）完成后尽快回显真实房间号或报错原因
      window.setTimeout(() => apiRequest('/api/danmaku/status').then(renderDanmakuStatus).catch(() => {}), 700);
      window.setTimeout(() => apiRequest('/api/danmaku/status').then(renderDanmakuStatus).catch(() => {}), 1800);
    } catch (err) {
      showToast(err.message, true);
    }
  });

  $('btn-dm-disconnect').addEventListener('click', () =>
    runAction(() => apiRequest('/api/danmaku/disconnect', 'POST'), renderDanmakuStatus, '已断开弹幕连接'));

  $('btn-dm-style-apply').addEventListener('click', async () => {
    try {
      const res = await apiRequest('/api/overlay/config', 'POST', {
        danmakuTheme: $('sel-dm-theme').value,
        danmakuMode: $('sel-dm-mode').value
      });
      renderOverlayStatus(res);
      saveLocalVisualPrefs(res.visualConfig);
      showToast('弹幕主题样式已同步至 OBS');
    } catch (err) {
      showToast(err.message, true);
    }
  });

  $('btn-add-blocked').addEventListener('click', async () => {
    const word = $('input-blocked-word').value.trim();
    if (!word) {
      showToast('请输入要屏蔽的关键词', true);
      return;
    }
    try {
      const res = await apiRequest('/api/danmaku/blocked-words', 'POST', { word });
      $('input-blocked-word').value = '';
      renderDanmakuStatus(res);
      showToast(`已添加屏蔽词：${word}`);
    } catch (err) {
      showToast(err.message, true);
    }
  });

  $('btn-dm-filter-save').addEventListener('click', async () => {
    try {
      await apiRequest('/api/danmaku/filters', 'POST', {
        filterSpam: $('chk-dm-spam').checked,
        minimumBadgeEnabled: $('chk-dm-badge-en').checked,
        minimumBadgeLevel: Math.max(0, Number($('input-dm-badge-lvl').value) || 0)
      });
      const res = await apiRequest('/api/danmaku/linkage', 'POST', {
        giftTimerDeltaSeconds: Number($('input-dm-gift-delta').value) || 0
      });
      renderDanmakuStatus(res, true);
      showToast('过滤与礼物联动规则已保存');
    } catch (err) {
      showToast(err.message, true);
    }
  });

  // ---- 互动 PK 控制 ----
  $('btn-pk-save').addEventListener('click', () =>
    runAction(
      () => apiRequest('/api/pk/configure', 'POST', {
        keywordA: $('input-pk-kwa').value.trim(),
        keywordB: $('input-pk-kwb').value.trim(),
        thresholdHigh: Number($('input-pk-high').value) || 10,
        thresholdLow: Number($('input-pk-low').value) || 0,
        mode: $('sel-pk-mode').value,
        windowSeconds: Number($('input-pk-window').value) || 0
      }),
      (d) => renderPkStatus(d, true),
      'PK 参数已更新并生效'
    ));

  $('btn-pk-reset').addEventListener('click', () =>
    runAction(() => apiRequest('/api/pk/reset', 'POST'), renderPkStatus, 'PK 比分已重置'));

  $('btn-pk-stop').addEventListener('click', () =>
    runAction(() => apiRequest('/api/pk/stop', 'POST'), renderPkStatus, 'PK 引擎已停止'));

  $('sel-pk-anim').addEventListener('change', () => {
    stopPkPreview();
    $('pk-preview-wrap').hidden = true;
    setPkAnimError('');
    renderPkStateMapping();
  });

  $('btn-pk-scan').addEventListener('click', () => scanPkAssets(true));

  $('btn-pk-autofill').addEventListener('click', () => {
    const mode = $('sel-pk-anim').value;
    if (mode === 'lottie') {
      if (Object.keys(scannedPkAssets.suggestedLottieUrls).length === 0) {
        setPkAnimError('未扫描到可自动匹配的 Lottie .json 文件，请将 state-1.json～state-5.json 放入 assets/pk/ 后重扫');
        showToast('未发现可自动匹配的 Lottie JSON', true);
        return;
      }
      draftPkLottieUrls = { ...scannedPkAssets.suggestedLottieUrls };
      setPkAnimError('');
      renderPkStateMapping();
      showToast('已按扫描结果自动填充 Lottie 状态路径');
    } else if (mode === 'frames') {
      if (Object.keys(scannedPkAssets.suggestedFrameSources).length === 0) {
        setPkAnimError('未扫描到可自动匹配的 GIF / PNG 序列帧，请将素材放入 assets/pk/ 或 assets/pk/state-1/ 后重扫');
        showToast('未发现可自动匹配的序列帧素材', true);
        return;
      }
      draftPkFrameSources = { ...scannedPkAssets.suggestedFrameSources };
      setPkAnimError('');
      renderPkStateMapping();
      showToast('已按扫描结果自动填充序列帧状态映射');
    } else {
      showToast('CSS 动画模式无需外部素材文件');
    }
  });

  $('btn-pk-preview-close').addEventListener('click', () => {
    stopPkPreview();
    $('pk-preview-wrap').hidden = true;
  });

  $('btn-pk-anim-apply').addEventListener('click', async () => {
    const mode = $('sel-pk-anim').value;
    const fps = Math.max(1, Math.min(60, Number($('input-pk-fps').value) || 12));
    const statsDisplayMode = $('sel-pk-stats-mode').value;
    const stageFit = $('sel-pk-stage-fit').value;
    setPkAnimError('');

    if (mode === 'lottie' && Object.keys(draftPkLottieUrls).length === 0 && scannedPkAssets.lottieFiles.length === 0) {
      setPkAnimError('提示：当前 assets/pk/ 中尚未检测到 .json 文件，OBS 端加载 state-1.json～state-5.json 时将报告 404 并回退到 CSS 动画');
    }
    if (mode === 'frames' && Object.keys(draftPkFrameSources).length === 0 && scannedPkAssets.frameGroups.length === 0) {
      setPkAnimError('提示：当前 assets/pk/ 中尚未检测到 GIF / PNG 序列帧，OBS 端加载失败时将报告 404 并回退到 CSS 动画');
    }

    try {
      const res = await apiRequest('/api/overlay/config', 'POST', {
        pkAnimMode: mode,
        pkFps: fps,
        pkStatsDisplayMode: statsDisplayMode,
        pkStageFit: stageFit,
        pkLottieUrls: draftPkLottieUrls,
        pkFrameSources: draftPkFrameSources
      });
      renderOverlayStatus(res, true);
      saveLocalVisualPrefs(res.visualConfig);
      showToast('PK 画面模式、统计样式与素材配置已同步至 OBS');
    } catch (err) {
      setPkAnimError(err.message);
      showToast(err.message, true);
    }
  });

  // ---- PK 用户投票播报自定义下拉窗口 ----
  $('sel-pk-vote-preset').addEventListener('change', () => {
    const preset = $('sel-pk-vote-preset').value;
    if (PK_VOTE_PRESETS[preset]) {
      $('input-pk-vote-template').value = PK_VOTE_PRESETS[preset];
    }
    updateVotePreview();
  });

  document.querySelectorAll('[data-insert-token]').forEach((chip) => {
    chip.addEventListener('click', () => {
      const input = $('input-pk-vote-template');
      const token = chip.dataset.insertToken;
      const current = input.value.trim();
      input.value = current ? `${current} ${token}` : token;
      $('sel-pk-vote-preset').value = 'custom';
      updateVotePreview();
    });
  });

  [
    'chk-pk-vote-en',
    'input-pk-vote-template',
    'input-pk-vote-custom',
    'input-pk-vote-text-a',
    'input-pk-vote-text-b',
    'sel-pk-vote-pos',
    'input-pk-vote-max',
    'input-pk-vote-sec'
  ].forEach((id) => {
    const el = $(id);
    if (!el) return;
    const evt = el.tagName === 'SELECT' || el.type === 'checkbox' ? 'change' : 'input';
    el.addEventListener(evt, () => {
      if (id === 'input-pk-vote-template') {
        $('sel-pk-vote-preset').value = 'custom';
      }
      updateVotePreview();
    });
  });

  $('btn-pk-vote-save').addEventListener('click', async () => {
    try {
      const voteConfig = collectVoteConfigFromInputs();
      const res = await apiRequest('/api/overlay/config', 'POST', { pkVoteConfig: voteConfig });
      renderOverlayStatus(res, true);
      saveLocalVisualPrefs(res.visualConfig);
      showToast('用户投票播报配置已保存并同步至 OBS');
    } catch (err) {
      showToast(err.message, true);
    }
  });

  $('btn-pk-vote-test').addEventListener('click', async () => {
    try {
      // 先同步当前草稿播报模板再发送测试投票，确保所见即所得
      const voteConfig = collectVoteConfigFromInputs();
      const cfgRes = await apiRequest('/api/overlay/config', 'POST', { pkVoteConfig: voteConfig });
      renderOverlayStatus(cfgRes, false);
      saveLocalVisualPrefs(cfgRes.visualConfig);

      const kwA = latestPkState.keywordA || 'A';
      await apiRequest('/api/pk/danmaku', 'POST', {
        text: `${kwA} 加油冲冲冲！`,
        username: '主播小迷弟',
        badgeName: '高能',
        badgeLevel: 20
      });
      await refreshAll(false);
      showToast(`已发送测试投票：主播小迷弟 -> ${kwA}`);
    } catch (err) {
      showToast(err.message, true);
    }
  });

  // ---- 网易云音乐控制 ----
  $('btn-music-mode-a').addEventListener('click', () =>
    runAction(() => apiRequest('/api/music/mode', 'POST', { mode: 'MODE_A' }), renderMusicStatus, '已切至模式 A（Windows 窗口监听）'));
  $('btn-music-mode-b').addEventListener('click', () =>
    runAction(() => apiRequest('/api/music/mode', 'POST', { mode: 'MODE_B' }), renderMusicStatus, '已切至模式 B（本地 API 轮询）'));

  $('btn-music-save').addEventListener('click', () =>
    runAction(
      () => apiRequest('/api/music/config', 'POST', {
        localApiUrl: $('input-music-url').value.trim(),
        lyricsEnabled: $('chk-music-lyrics').checked
      }),
      (d) => renderMusicStatus(d, true),
      '网易云监听配置已保存'
    ));

  $('btn-music-poll').addEventListener('click', () =>
    runAction(() => apiRequest('/api/music/poll', 'POST'), renderMusicStatus, '已触发即时刷新'));
  $('btn-music-clear-cache').addEventListener('click', () =>
    runAction(() => apiRequest('/api/music/cache/clear', 'POST'), renderMusicStatus, '歌曲缓存已清空'));

  // ---- 本地联调与模拟测试面板 ----
  document.querySelectorAll('[data-copy-url]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const fullUrl = `${window.location.origin}${btn.dataset.copyUrl}`;
      try {
        await navigator.clipboard.writeText(fullUrl);
        showToast(`已复制：${fullUrl}`);
      } catch (_) {
        showToast(fullUrl);
      }
    });
  });

  $('btn-mock-normal').addEventListener('click', () =>
    runAction(
      () => apiRequest('/api/danmaku/mock', 'POST', {
        username: '测试水友',
        content: $('input-mock-content').value.trim() || '666 这一波操作太强了！',
        badgeName: '粉丝',
        badgeLevel: 8,
        isGift: false
      }),
      (res) => renderDanmakuStatus(res.status),
      '已发送模拟普通弹幕'
    ));

  $('btn-mock-gift').addEventListener('click', () =>
    runAction(
      () => apiRequest('/api/danmaku/mock', 'POST', {
        username: '榜一大哥',
        content: '投喂 宇宙飞船 x1',
        badgeName: '舰长',
        badgeLevel: 28,
        isGift: true
      }),
      (res) => renderDanmakuStatus(res.status),
      '已发送模拟高能礼物弹幕'
    ));

  $('btn-mock-high-badge').addEventListener('click', () =>
    runAction(
      () => apiRequest('/api/danmaku/mock', 'POST', {
        username: '资深铁粉',
        content: '高能弹幕进场测试！',
        badgeName: '高能',
        badgeLevel: 22,
        isGift: false
      }),
      (res) => renderDanmakuStatus(res.status),
      '已发送高等级勋章弹幕'
    ));

  $('btn-mock-stream').addEventListener('click', () =>
    runAction(
      () => apiRequest('/api/danmaku/mock/stream', 'POST', {
        enabled: !mockStreamActive,
        intervalMillis: 1800
      }),
      renderDanmakuStatus,
      mockStreamActive ? '已停止自动模拟弹幕流' : '已开启自动模拟弹幕流'
    ));

  document.querySelectorAll('[data-pk-state]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const state = Number(btn.dataset.pkState);
      runAction(
        () => apiRequest('/api/pk/simulate', 'POST', { state }),
        renderPkStatus,
        `已手动切换至 PK State ${state}`
      );
    });
  });

  $('btn-pk-hit-a').addEventListener('click', () =>
    runAction(
      () => apiRequest('/api/danmaku/mock', 'POST', {
        username: 'A队应援',
        content: latestPkState.keywordA || 'A',
        badgeName: 'A粉',
        badgeLevel: 12,
        isGift: false
      }),
      () => refreshAll(false),
      `已发送关键词 A (${latestPkState.keywordA || 'A'}) 弹幕`
    ));

  $('btn-pk-hit-b').addEventListener('click', () =>
    runAction(
      () => apiRequest('/api/danmaku/mock', 'POST', {
        username: 'B队应援',
        content: latestPkState.keywordB || 'B',
        badgeName: 'B粉',
        badgeLevel: 12,
        isGift: false
      }),
      () => refreshAll(false),
      `已发送关键词 B (${latestPkState.keywordB || 'B'}) 弹幕`
    ));

  const pushMockSong = (isPlaying) => {
    const payload = {
      songName: $('input-mock-song').value.trim() || '海阔天空',
      artist: $('input-mock-artist').value.trim() || 'Beyond',
      album: '模拟专辑',
      duration: 300,
      progress: 88,
      isPlaying,
      lyric: $('input-mock-lyric').value.trim()
    };
    return runAction(
      async () => {
        if (payload.lyric) {
          await apiRequest('/api/music/lyrics', 'POST', { enabled: true });
        }
        return apiRequest('/api/music/test', 'POST', payload);
      },
      (d) => renderMusicStatus(d, true),
      isPlaying ? `已推送测试歌曲：${payload.songName}` : `已推送暂停状态：${payload.songName}`
    );
  };

  $('btn-mock-music-play').addEventListener('click', () => pushMockSong(true));
  $('btn-mock-music-pause').addEventListener('click', () => pushMockSong(false));

  $('btn-mock-music-next').addEventListener('click', async () => {
    sampleTrackIdx = (sampleTrackIdx + 1) % SAMPLE_TRACKS.length;
    const sample = SAMPLE_TRACKS[sampleTrackIdx];
    $('input-mock-song').value = sample.songName;
    $('input-mock-artist').value = sample.artist;
    $('input-mock-lyric').value = sample.lyric;
    try {
      await apiRequest('/api/music/lyrics', 'POST', { enabled: true });
      const data = await apiRequest('/api/music/test', 'POST', { ...sample, isPlaying: true });
      renderMusicStatus(data, true);
      showToast(`已切换示例歌曲：${sample.songName}`);
    } catch (err) {
      showToast(err.message, true);
    }
  });
}

async function runAction(actionFn, onSuccess, successMsg) {
  try {
    const result = await actionFn();
    if (onSuccess) {
      onSuccess(result);
    }
    if (successMsg) {
      showToast(successMsg);
    }
  } catch (err) {
    showToast(err.message || '操作失败', true);
  }
}

function collectVoteConfigFromInputs() {
  const sec = Math.max(1, Math.min(20, Number($('input-pk-vote-sec').value) || 4.5));
  return {
    enabled: $('chk-pk-vote-en').checked,
    preset: $('sel-pk-vote-preset').value || 'standard',
    template: $('input-pk-vote-template').value,
    customText: $('input-pk-vote-custom').value.trim(),
    textA: $('input-pk-vote-text-a').value.trim(),
    textB: $('input-pk-vote-text-b').value.trim(),
    position: $('sel-pk-vote-pos').value || 'bottom-center',
    maxItems: Math.max(1, Math.min(8, Math.round(Number($('input-pk-vote-max').value) || 3))),
    durationMs: Math.round(sec * 1000)
  };
}

function syncVoteConfigInputs(cfg) {
  if (!cfg) return;
  if (typeof cfg.enabled === 'boolean') $('chk-pk-vote-en').checked = cfg.enabled;
  if (cfg.preset && $('sel-pk-vote-preset').querySelector(`option[value="${cfg.preset}"]`)) {
    $('sel-pk-vote-preset').value = cfg.preset;
  } else {
    $('sel-pk-vote-preset').value = 'custom';
  }
  if (typeof cfg.template === 'string') $('input-pk-vote-template').value = cfg.template;
  if (typeof cfg.customText === 'string') $('input-pk-vote-custom').value = cfg.customText;
  if (typeof cfg.textA === 'string') $('input-pk-vote-text-a').value = cfg.textA;
  if (typeof cfg.textB === 'string') $('input-pk-vote-text-b').value = cfg.textB;
  if (cfg.position) $('sel-pk-vote-pos').value = cfg.position;
  if (cfg.maxItems !== undefined) $('input-pk-vote-max').value = String(cfg.maxItems);
  if (cfg.durationMs !== undefined) $('input-pk-vote-sec').value = String((Number(cfg.durationMs) / 1000).toFixed(1).replace(/\.0$/, ''));
  updateVotePreview();
}

function updateVotePreview() {
  const cfg = collectVoteConfigFromInputs();
  const badge = $('pk-vote-en-badge');
  if (badge) {
    badge.textContent = cfg.enabled ? '已开启' : '已关闭';
    badge.className = `badge ${cfg.enabled ? 'badge--success' : 'badge--muted'}`;
  }
  const previewEl = $('pk-vote-preview');
  if (!previewEl) return;
  if (!cfg.enabled) {
    previewEl.textContent = '（投票播报已关闭）';
    return;
  }
  const kwA = latestPkState.keywordA || '原神';
  const raw = (cfg.template || PK_VOTE_PRESETS.standard)
    .replace(/\{username\}/g, '主播小迷弟')
    .replace(/\{keyword\}/g, kwA)
    .replace(/\{side\}/g, 'A')
    .replace(/\{hits\}/g, '1')
    .replace(/\{sideCount\}/g, '12')
    .replace(/\{sideRatio\}/g, '60%')
    .replace(/\{totalCount\}/g, '20')
    .replace(/\{badge\}/g, '高能 Lv.20')
    .replace(/\{content\}/g, `${kwA} 加油！`)
    .replace(/\{sideText\}/g, cfg.textA || '')
    .replace(/\{customText\}/g, cfg.customText || '')
    .replace(/\s{2,}/g, ' ')
    .replace(/^[\s·|]+|[\s·|]+$/g, '');
  previewEl.textContent = raw || '（模板为空）';
}

/* ============================================================================
 * AI 助手标签页懒加载（支持自定义地址，不影响 Java 独立运行）
 * ============================================================================ */

const AI_ASSISTANT_FALLBACK_URL = '/ai.html';
let aiIframeLoaded = false;

function normalizeAiAssistantUrl(raw) {
  const trimmed = String(raw || '').trim();
  if (/^https?:\/\//i.test(trimmed) || trimmed.startsWith('/')) {
    return trimmed;
  }
  return DEFAULT_AI_ASSISTANT_URL;
}

function getSavedAiAssistantUrl() {
  try {
    return normalizeAiAssistantUrl(
      window.localStorage.getItem(AI_ASSISTANT_URL_STORAGE_KEY) || DEFAULT_AI_ASSISTANT_URL
    );
  } catch (_) {
    return DEFAULT_AI_ASSISTANT_URL;
  }
}

async function probeAiAssistantUrl(url) {
  if (url.startsWith('/')) {
    return true;
  }
  const controller = new AbortController();
  const timer = window.setTimeout(() => controller.abort(), 1500);
  try {
    const resp = await fetch(`${url.replace(/\/+$/, '')}/api/ai/public-config`, {
      method: 'GET',
      cache: 'no-store',
      signal: controller.signal
    });
    return resp.ok;
  } catch (_) {
    return false;
  } finally {
    window.clearTimeout(timer);
  }
}

async function loadAiAssistantIframe(forceReload = false) {
  const input = $('input-ai-url');
  const iframe = $('ai-assistant-iframe');
  const link = $('link-ai-open');
  if (!iframe) return;

  let url = normalizeAiAssistantUrl(input ? input.value : getSavedAiAssistantUrl());
  if (!forceReload && url === DEFAULT_AI_ASSISTANT_URL) {
    const reachable = await probeAiAssistantUrl(url);
    if (!reachable) {
      url = AI_ASSISTANT_FALLBACK_URL;
      showToast('独立端口 3001 未启用，已自动回退同源 /ai.html');
    }
  }
  if (input) input.value = url;
  if (link) link.href = url;
  try {
    window.localStorage.setItem(AI_ASSISTANT_URL_STORAGE_KEY, url);
  } catch (_) {
    // ignore storage errors
  }

  if (forceReload || !aiIframeLoaded || iframe.getAttribute('src') !== url) {
    iframe.setAttribute('src', url);
    aiIframeLoaded = true;
  }
}

function initAiAssistantPanel() {
  const input = $('input-ai-url');
  const link = $('link-ai-open');
  const btnLoad = $('btn-ai-load');
  const savedUrl = getSavedAiAssistantUrl();
  if (input) input.value = savedUrl;
  if (link) link.href = savedUrl;

  if (btnLoad) {
    btnLoad.addEventListener('click', () => {
      loadAiAssistantIframe(true);
      showToast(`已重新加载 AI 助手：${normalizeAiAssistantUrl(input?.value)}`);
    });
  }

  document.querySelectorAll('.dock-tab[data-tab="ai"]').forEach((tab) => {
    tab.addEventListener('click', () => {
      loadAiAssistantIframe(false);
    });
  });
}

document.addEventListener('DOMContentLoaded', async () => {
  initTabs();
  initAiAssistantPanel();
  bindEvents();
  await refreshAll(true);
  await scanPkAssets(false);
  updateVotePreview();
  // 每 3 秒同步实时计时器、PK 比分、播放状态与 WS 在线客户端数
  window.setInterval(() => {
    refreshAll(false);
  }, 3000);
});
