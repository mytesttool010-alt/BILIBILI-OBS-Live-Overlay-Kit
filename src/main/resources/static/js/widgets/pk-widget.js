/**
 * 挂件 3：关键词互动 PK 动画引擎（PK Widget）
 *
 * - 响应 PK_STATE_CHANGE 事件，在 state-1 ~ state-5 类名间平滑切换
 * - 展示 keywordA vs keywordB 实时比分、占比与动态倾斜进度条
 * - 封装三种可插拔动画渲染适配器：
 *   1. CssPkAdapter：CSS Class / Keyframe 模式（默认，零资源依赖）
 *   2. LottiePkAdapter：本地 lottie-web 矢量动画模式（等待运行时就绪 + fetch 预校验 + 明确错误诊断）
 *   3. FrameSequencePkAdapter：GIF / PNG 序列帧模式（支持自动扫描 /api/overlay/pk-assets、逐帧预加载与明确错误诊断）
 */

const STATE_LABELS = {
  1: 'A 绝对优势',
  2: 'A 微弱领先',
  3: '势均力敌',
  4: 'B 微弱领先',
  5: 'B 绝对优势'
};

/** 缓存一次自动发现请求，避免 5 个状态重复并发拉取 /api/overlay/pk-assets */
let cachedScannedAssetsPromise = null;

function fetchScannedPkAssets(forceRefresh = false) {
  if (!forceRefresh && cachedScannedAssetsPromise) {
    return cachedScannedAssetsPromise;
  }
  cachedScannedAssetsPromise = fetch('/api/overlay/pk-assets', { cache: 'no-store' })
    .then((res) => (res.ok ? res.json() : null))
    .catch(() => null);
  return cachedScannedAssetsPromise;
}

/** 等待本地 lottie-web 全局对象就绪，消除脚本异步加载导致的误降级竞态 */
function waitForLottieRuntime(timeoutMs = 5000) {
  const existing = window.lottie || window.bodymovin;
  if (existing && typeof existing.loadAnimation === 'function') {
    return Promise.resolve(existing);
  }
  return new Promise((resolve) => {
    const start = Date.now();
    const timer = window.setInterval(() => {
      const lib = window.lottie || window.bodymovin;
      if (lib && typeof lib.loadAnimation === 'function') {
        window.clearInterval(timer);
        resolve(lib);
        return;
      }
      if (Date.now() - start >= timeoutMs) {
        window.clearInterval(timer);
        resolve(null);
      }
    }, 40);
  });
}

function getMapValueForState(map, state) {
  if (!map || typeof map !== 'object') {
    return undefined;
  }
  return map[String(state)] ?? map[state];
}

/** 适配器 1：CSS Class / Keyframe 渲染模式 */
export class CssPkAdapter {
  constructor() {
    this.stageEl = null;
    this.orbAEl = null;
    this.orbBEl = null;
  }

  mount(stageEl) {
    this.stageEl = stageEl;
    stageEl.innerHTML = `
      <div class="pk-css-scene" aria-hidden="true">
        <div class="pk-css-orb pk-css-orb--a">A</div>
        <div class="pk-css-vs">VS</div>
        <div class="pk-css-orb pk-css-orb--b">B</div>
      </div>
    `;
    this.orbAEl = stageEl.querySelector('.pk-css-orb--a');
    this.orbBEl = stageEl.querySelector('.pk-css-orb--b');
  }

  setState(state, payload) {
    if (!this.orbAEl || !this.orbBEl || !payload) {
      return;
    }
    const labelA = String(payload.keywordA || 'A').trim();
    const labelB = String(payload.keywordB || 'B').trim();
    this.orbAEl.textContent = labelA.slice(0, 2);
    this.orbBEl.textContent = labelB.slice(0, 2);
  }

  destroy() {
    if (this.stageEl) {
      this.stageEl.innerHTML = '';
    }
    this.stageEl = null;
    this.orbAEl = null;
    this.orbBEl = null;
  }
}

/** 适配器 2：Lottie 矢量动画模式（本地 /js/vendor/lottie.min.js + 严格错误诊断 + 全屏适配） */
export class LottiePkAdapter {
  constructor(config = {}) {
    this.explicitUrls = config.urls && typeof config.urls === 'object' ? { ...config.urls } : {};
    this.stageFit = config.stageFit === 'contain' ? 'contain' : 'cover';
    this.onError = typeof config.onError === 'function' ? config.onError : null;
    this.onLoaded = typeof config.onLoaded === 'function' ? config.onLoaded : null;
    this.stageEl = null;
    this.layerEl = null;
    this.currentAnim = null;
    this.activeState = null;
    this.activeUrl = '';
    this.loadToken = 0;
    this.fallbackAdapter = new CssPkAdapter();
    this.usingFallback = false;
  }

  mount(stageEl) {
    this.stageEl = stageEl;
    stageEl.innerHTML = '<div class="pk-lottie-layer"></div>';
    this.layerEl = stageEl.querySelector('.pk-lottie-layer');
    this.usingFallback = false;
  }

  setState(state, payload) {
    if (!this.stageEl) {
      return;
    }
    const token = ++this.loadToken;
    this.loadStateAsync(token, state, payload);
  }

  async loadStateAsync(token, state, payload) {
    const lottieLib = await waitForLottieRuntime(5000);
    if (token !== this.loadToken || !this.stageEl) {
      return;
    }
    if (!lottieLib) {
      this.activateFallback(
        state,
        payload,
        `Lottie 运行时 (/js/vendor/lottie.min.js) 未就绪，已临时回退到 CSS 动画`
      );
      return;
    }

    let targetUrl = getMapValueForState(this.explicitUrls, state);
    if (!targetUrl) {
      const scanned = await fetchScannedPkAssets();
      if (token !== this.loadToken || !this.stageEl) {
        return;
      }
      targetUrl = getMapValueForState(scanned?.suggestedLottieUrls, state) || `/assets/pk/state-${state}.json`;
    }

    if (this.activeState === state && this.activeUrl === targetUrl && this.currentAnim && !this.usingFallback) {
      return;
    }

    let animationData;
    try {
      const response = await fetch(targetUrl, { cache: 'no-store' });
      if (token !== this.loadToken || !this.stageEl) {
        return;
      }
      if (!response.ok) {
        throw new Error(`HTTP ${response.status} (${targetUrl})`);
      }
      const rawText = await response.text();
      try {
        animationData = JSON.parse(rawText);
      } catch (parseErr) {
        throw new Error(`文件内容不是合法 JSON (${targetUrl}): ${parseErr.message}`);
      }
      if (!animationData || typeof animationData !== 'object' || (!Array.isArray(animationData.layers) && !animationData.v)) {
        throw new Error(`JSON 缺少 Lottie 必备字段 layers/v (${targetUrl})`);
      }
    } catch (error) {
      if (token !== this.loadToken || !this.stageEl) {
        return;
      }
      this.activateFallback(state, payload, `State ${state} Lottie 加载失败：${error.message}`);
      return;
    }

    if (token !== this.loadToken || !this.stageEl) {
      return;
    }

    this.activeState = state;
    this.activeUrl = targetUrl;
    this.usingFallback = false;
    this.destroyCurrentAnimation();

    if (!this.layerEl || !this.stageEl.contains(this.layerEl)) {
      this.stageEl.innerHTML = '<div class="pk-lottie-layer"></div>';
      this.layerEl = this.stageEl.querySelector('.pk-lottie-layer');
    } else {
      this.layerEl.innerHTML = '';
    }

    try {
      const anim = lottieLib.loadAnimation({
        container: this.layerEl,
        renderer: 'svg',
        loop: true,
        autoplay: true,
        animationData,
        rendererSettings: {
          preserveAspectRatio: this.stageFit === 'contain' ? 'xMidYMid meet' : 'xMidYMid slice'
        }
      });
      this.currentAnim = anim;
      if (this.onLoaded) {
        this.onLoaded({ mode: 'lottie', state, source: targetUrl });
      }
    } catch (error) {
      this.activateFallback(state, payload, `State ${state} Lottie 渲染异常：${error.message}`);
    }
  }

  activateFallback(state, payload, reason) {
    if (reason) {
      console.warn(`[PkWidget:Lottie] ${reason}`);
      if (this.onError) {
        this.onError(reason);
      }
    }
    this.destroyCurrentAnimation();
    if (!this.usingFallback && this.stageEl) {
      this.usingFallback = true;
      this.fallbackAdapter.mount(this.stageEl);
    }
    this.fallbackAdapter.setState(state, payload);
  }

  destroyCurrentAnimation() {
    if (this.currentAnim && typeof this.currentAnim.destroy === 'function') {
      try {
        this.currentAnim.destroy();
      } catch (_) {
        // ignore lottie teardown errors
      }
    }
    this.currentAnim = null;
  }

  destroy() {
    this.loadToken += 1;
    this.destroyCurrentAnimation();
    if (this.usingFallback) {
      this.fallbackAdapter.destroy();
    }
    if (this.stageEl) {
      this.stageEl.innerHTML = '';
    }
    this.stageEl = null;
    this.layerEl = null;
    this.activeState = null;
    this.activeUrl = '';
  }
}

/** 适配器 3：GIF / PNG 序列帧模式（支持自动扫描 PNG 序列帧、预加载缓存与明确错误提示） */
export class FrameSequencePkAdapter {
  constructor(config = {}) {
    this.fps = Math.max(1, Number(config.fps) || 12);
    this.explicitSources = config.sources && typeof config.sources === 'object' ? { ...config.sources } : {};
    this.onError = typeof config.onError === 'function' ? config.onError : null;
    this.onLoaded = typeof config.onLoaded === 'function' ? config.onLoaded : null;
    this.stageEl = null;
    this.imgEl = null;
    this.frames = [];
    this.preloadedImages = [];
    this.frameIndex = 0;
    this.lastFrameTime = 0;
    this.rafId = null;
    this.activeState = null;
    this.activeSignature = '';
    this.loadToken = 0;
    this.fallbackAdapter = new CssPkAdapter();
    this.usingFallback = false;
  }

  mount(stageEl) {
    this.stageEl = stageEl;
    stageEl.innerHTML = '<div class="pk-frames-layer"><img alt="PK Animation" /></div>';
    this.imgEl = stageEl.querySelector('.pk-frames-layer img');
    this.usingFallback = false;
  }

  setState(state, payload) {
    if (!this.stageEl) {
      return;
    }
    const token = ++this.loadToken;
    this.loadStateAsync(token, state, payload);
  }

  async loadStateAsync(token, state, payload) {
    let entry = getMapValueForState(this.explicitSources, state);
    if (!entry || (Array.isArray(entry) && entry.length === 0)) {
      const scanned = await fetchScannedPkAssets();
      if (token !== this.loadToken || !this.stageEl) {
        return;
      }
      entry = getMapValueForState(scanned?.suggestedFrameSources, state) || `/assets/pk/state-${state}.gif`;
    }

    const resolvedFrames = resolveFramesEntry(entry);
    if (resolvedFrames.length === 0) {
      this.activateFallback(state, payload, `State ${state} 未配置有效的 GIF / PNG 序列帧路径`);
      return;
    }

    const signature = `${state}::${resolvedFrames.join('|')}`;
    if (this.activeSignature === signature && !this.usingFallback) {
      return;
    }

    this.stopLoop();
    this.activeState = state;
    this.activeSignature = signature;

    // 预校验首帧，确保 404 时给出明确诊断信息而非静默坏图
    try {
      await preloadImage(resolvedFrames[0]);
    } catch (_) {
      if (token !== this.loadToken || !this.stageEl) {
        return;
      }
      this.activateFallback(
        state,
        payload,
        `State ${state} 序列帧资源加载失败 (404/无法解码)：${resolvedFrames[0]}`
      );
      return;
    }

    if (token !== this.loadToken || !this.stageEl) {
      return;
    }

    this.usingFallback = false;
    if (!this.imgEl || !this.stageEl.contains(this.imgEl)) {
      this.stageEl.innerHTML = '<div class="pk-frames-layer"><img alt="PK Animation" /></div>';
      this.imgEl = this.stageEl.querySelector('.pk-frames-layer img');
    }

    this.frames = resolvedFrames;
    this.frameIndex = 0;
    this.lastFrameTime = 0;
    this.imgEl.onerror = () => {
      const brokenUrl = this.frames[this.frameIndex] || resolvedFrames[0];
      this.activateFallback(state, payload, `State ${state} 序列帧播放中断：${brokenUrl}`);
    };
    this.imgEl.src = this.frames[0];

    // 后台预热其余 PNG 帧，避免循环播放时闪烁或重复请求
    this.preloadedImages = [];
    if (this.frames.length > 1) {
      this.frames.forEach((url) => {
        const img = new Image();
        img.src = url;
        this.preloadedImages.push(img);
      });
      this.startLoop();
    }

    if (this.onLoaded) {
      this.onLoaded({ mode: 'frames', state, count: this.frames.length, source: this.frames[0] });
    }
  }

  startLoop() {
    this.stopLoop();
    const intervalMs = 1000 / this.fps;
    const tick = (now) => {
      if (!this.imgEl || this.usingFallback || this.frames.length <= 1) {
        this.rafId = null;
        return;
      }
      if (!this.lastFrameTime || now - this.lastFrameTime >= intervalMs) {
        this.frameIndex = (this.frameIndex + 1) % this.frames.length;
        this.imgEl.src = this.frames[this.frameIndex];
        this.lastFrameTime = now;
      }
      this.rafId = window.requestAnimationFrame(tick);
    };
    this.rafId = window.requestAnimationFrame(tick);
  }

  stopLoop() {
    if (this.rafId !== null) {
      window.cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
  }

  activateFallback(state, payload, reason) {
    if (reason) {
      console.warn(`[PkWidget:Frames] ${reason}`);
      if (this.onError) {
        this.onError(reason);
      }
    }
    this.stopLoop();
    if (!this.usingFallback && this.stageEl) {
      this.usingFallback = true;
      this.fallbackAdapter.mount(this.stageEl);
    }
    this.fallbackAdapter.setState(state, payload);
  }

  destroy() {
    this.loadToken += 1;
    this.stopLoop();
    if (this.usingFallback) {
      this.fallbackAdapter.destroy();
    }
    if (this.stageEl) {
      this.stageEl.innerHTML = '';
    }
    this.stageEl = null;
    this.imgEl = null;
    this.frames = [];
    this.preloadedImages = [];
    this.activeState = null;
    this.activeSignature = '';
  }
}

export function resolveFramesEntry(entry) {
  if (!entry) {
    return [];
  }
  if (typeof entry === 'string') {
    return entry.trim() ? [entry.trim()] : [];
  }
  if (Array.isArray(entry)) {
    return entry.filter((url) => typeof url === 'string' && url.trim()).map((u) => u.trim());
  }
  if (typeof entry === 'object' && typeof entry.pattern === 'string') {
    const count = Math.max(1, Number(entry.count) || 1);
    const startIndex = Number(entry.startIndex ?? 1);
    const pad = Math.max(0, Number(entry.pad) || 0);
    const urls = [];
    for (let i = 0; i < count; i += 1) {
      const indexStr = String(startIndex + i).padStart(pad, '0');
      urls.push(entry.pattern.replace(/\{i\}/g, indexStr));
    }
    return urls;
  }
  return [];
}

function preloadImage(url) {
  return new Promise((resolve, reject) => {
    const img = new Image();
    img.onload = () => resolve(img);
    img.onerror = () => reject(new Error(`Failed to load ${url}`));
    img.src = url;
  });
}

const DEFAULT_VOTE_CONFIG = {
  enabled: true,
  preset: 'standard',
  template: '{username} 投给了 {keyword}！{sideText} {customText}',
  customText: '',
  textA: '',
  textB: '',
  position: 'bottom-center',
  maxItems: 3,
  durationMs: 4500
};

/** 按用户自定义模板与占位符生成投票播报段落数组（安全纯文本分段，高亮用户名与关键词） */
export function buildVoteDisplaySegments(voter, statePayload, voteConfig = {}) {
  const cfg = { ...DEFAULT_VOTE_CONFIG, ...(voteConfig || {}) };
  const template = typeof cfg.template === 'string' && cfg.template.trim()
    ? cfg.template
    : DEFAULT_VOTE_CONFIG.template;

  const side = String(voter?.side || 'A').toUpperCase();
  const countA = Math.max(0, Number(statePayload?.countA ?? 0));
  const countB = Math.max(0, Number(statePayload?.countB ?? 0));
  const totalCount = countA + countB;
  const sideCount = side === 'B' ? countB : (side === 'BOTH' ? totalCount : countA);
  const sideRatioNum = totalCount === 0
    ? 50
    : Math.round((sideCount / totalCount) * 100);

  const badgeName = String(voter?.badgeName || '').trim();
  const badgeLevel = Math.max(0, Number(voter?.badgeLevel || 0));
  const badgeText = badgeName
    ? (badgeLevel > 0 ? `${badgeName} Lv.${badgeLevel}` : badgeName)
    : (badgeLevel > 0 ? `Lv.${badgeLevel}` : '');

  const sideText = side === 'A'
    ? String(cfg.textA || '').trim()
    : (side === 'B' ? String(cfg.textB || '').trim() : '');

  const replacements = {
    username: String(voter?.username || '热心观众').trim() || '热心观众',
    keyword: String(voter?.keyword || (side === 'B' ? statePayload?.keywordB : statePayload?.keywordA) || '').trim(),
    side: side === 'BOTH' ? 'A/B' : side,
    hits: String(Math.max(1, Number(voter?.hits || 1))),
    sideCount: String(sideCount),
    sideRatio: `${sideRatioNum}%`,
    totalCount: String(totalCount),
    badge: badgeText,
    content: String(voter?.content || '').trim(),
    customText: String(cfg.customText || '').trim(),
    sideText
  };

  // 若无粉丝牌，自动清理包裹 {badge} 的空括号 [ ] / 【 】
  let normalizedTemplate = template;
  if (!badgeText) {
    normalizedTemplate = normalizedTemplate
      .replace(/\[\s*\{badge\}\s*\]/g, '')
      .replace(/【\s*\{badge\}\s*】/g, '')
      .replace(/\(\s*\{badge\}\s*\)/g, '');
  }

  const tokenRegex = /\{(username|keyword|side|hits|sideCount|sideRatio|totalCount|badge|content|customText|sideText)\}/g;
  const segments = [];
  let cursor = 0;
  let match;

  while ((match = tokenRegex.exec(normalizedTemplate)) !== null) {
    if (match.index > cursor) {
      segments.push({ kind: 'text', value: normalizedTemplate.slice(cursor, match.index) });
    }
    const key = match[1];
    const value = replacements[key] ?? '';
    if (value) {
      const kind = key === 'username' ? 'user' : (key === 'keyword' ? 'keyword' : 'text');
      segments.push({ kind, value });
    }
    cursor = match.index + match[0].length;
  }
  if (cursor < normalizedTemplate.length) {
    segments.push({ kind: 'text', value: normalizedTemplate.slice(cursor) });
  }

  // 合并相邻纯文本段并清理多余连续空白/尾随分隔符
  const merged = [];
  for (const seg of segments) {
    if (seg.kind === 'text') {
      const cleaned = seg.value.replace(/\s{2,}/g, ' ');
      if (merged.length > 0 && merged[merged.length - 1].kind === 'text') {
        merged[merged.length - 1].value += cleaned;
      } else {
        merged.push({ kind: 'text', value: cleaned });
      }
    } else {
      merged.push(seg);
    }
  }
  if (merged.length > 0 && merged[0].kind === 'text') {
    merged[0].value = merged[0].value.replace(/^[\s·|]+/, '');
  }
  if (merged.length > 0 && merged[merged.length - 1].kind === 'text') {
    merged[merged.length - 1].value = merged[merged.length - 1].value.replace(/[\s·|]+$/, '');
  }
  return merged.filter((s) => s.value.length > 0);
}

export class PkWidget {
  constructor(container, options = {}) {
    this.container = container;
    this.debugMode = Boolean(options.debugMode);
    this.currentState = 3;
    this.lastError = '';
    this.statsDisplayMode = options.statsDisplayMode === 'text' ? 'text' : 'bar';
    this.stageFit = options.stageFit === 'contain' ? 'contain' : 'cover';
    this.voteConfig = { ...DEFAULT_VOTE_CONFIG, ...(options.voteConfig || {}) };
    this.lastVoterSignature = '';
    this.activeVoteToasts = new Set();

    this.lastPayload = {
      keywordA: 'A',
      keywordB: 'B',
      countA: 0,
      countB: 0,
      ratioA: 0.5,
      ratioB: 0.5,
      currentState: 3,
      prevState: 3,
      reason: 'INIT'
    };
    this.animMode = 'css';
    this.animConfig = options.animConfig || {};
    this.adapter = null;

    this.renderSkeleton();
    this.setStatsDisplayMode(this.statsDisplayMode);
    this.setStageFit(this.stageFit);
    this.setVoteConfig(this.voteConfig);
    this.setAnimationMode(options.animMode || 'css', this.animConfig);
    this.update(this.lastPayload);
  }

  renderSkeleton() {
    this.container.innerHTML = '';
    const root = document.createElement('section');
    root.className = 'pk-widget state-3';
    root.dataset.statsMode = this.statsDisplayMode;
    root.dataset.stageFit = this.stageFit;
    root.setAttribute('aria-label', '关键词互动 PK');
    root.innerHTML = `
      <div class="pk-widget__stage">
        <span class="pk-widget__status-pill">势均力敌</span>
        <div class="pk-widget__adapter-mount"></div>
        <div class="pk-widget__diag" hidden></div>
      </div>

      <div class="pk-vote-feed" data-pos="bottom-center" aria-live="polite"></div>

      <div class="pk-widget__hud">
        <div class="pk-widget__scoreboard">
          <div class="pk-side pk-side--a">
            <span class="pk-side__name" data-role="kw-a">A</span>
            <span class="pk-side__count" data-role="cnt-a">0</span>
            <span class="pk-side__ratio" data-role="ratio-a">50%</span>
          </div>
          <div class="pk-side pk-side--b">
            <span class="pk-side__name" data-role="kw-b">B</span>
            <span class="pk-side__count" data-role="cnt-b">0</span>
            <span class="pk-side__ratio" data-role="ratio-b">50%</span>
          </div>
        </div>
        <div class="pk-bar-wrap">
          <div class="pk-bar">
            <div class="pk-bar__fill pk-bar__fill--a"></div>
            <div class="pk-bar__fill pk-bar__fill--b"></div>
          </div>
          <div class="pk-bar__spark" aria-hidden="true"></div>
        </div>

        <div class="pk-text-stats" aria-label="PK 纯文本数据统计">
          <div class="pk-text-stats__primary">
            <span class="pk-text-stats__side pk-text-stats__side--a">
              <span data-role="txt-kw-a">A</span>
              <span class="pk-text-stats__num" data-role="txt-cnt-a">0</span>
              <span class="pk-text-stats__pct" data-role="txt-pct-a">50%</span>
            </span>
            <span class="pk-text-stats__sep" aria-hidden="true">·</span>
            <span class="pk-text-stats__lead" data-role="txt-lead">平局</span>
            <span class="pk-text-stats__sep" aria-hidden="true">·</span>
            <span class="pk-text-stats__side pk-text-stats__side--b">
              <span data-role="txt-kw-b">B</span>
              <span class="pk-text-stats__num" data-role="txt-cnt-b">0</span>
              <span class="pk-text-stats__pct" data-role="txt-pct-b">50%</span>
            </span>
          </div>
          <div class="pk-text-stats__secondary" data-role="txt-summary">总投票 0 · 势均力敌</div>
        </div>
      </div>
    `;
    this.container.appendChild(root);

    this.rootEl = root;
    this.statusPillEl = root.querySelector('.pk-widget__status-pill');
    this.adapterMountEl = root.querySelector('.pk-widget__adapter-mount');
    this.diagEl = root.querySelector('.pk-widget__diag');
    this.voteFeedEl = root.querySelector('.pk-vote-feed');
    this.kwAEl = root.querySelector('[data-role="kw-a"]');
    this.kwBEl = root.querySelector('[data-role="kw-b"]');
    this.cntAEl = root.querySelector('[data-role="cnt-a"]');
    this.cntBEl = root.querySelector('[data-role="cnt-b"]');
    this.ratioAEl = root.querySelector('[data-role="ratio-a"]');
    this.ratioBEl = root.querySelector('[data-role="ratio-b"]');
    this.fillAEl = root.querySelector('.pk-bar__fill--a');
    this.fillBEl = root.querySelector('.pk-bar__fill--b');
    this.sparkEl = root.querySelector('.pk-bar__spark');

    this.txtKwAEl = root.querySelector('[data-role="txt-kw-a"]');
    this.txtKwBEl = root.querySelector('[data-role="txt-kw-b"]');
    this.txtCntAEl = root.querySelector('[data-role="txt-cnt-a"]');
    this.txtCntBEl = root.querySelector('[data-role="txt-cnt-b"]');
    this.txtPctAEl = root.querySelector('[data-role="txt-pct-a"]');
    this.txtPctBEl = root.querySelector('[data-role="txt-pct-b"]');
    this.txtLeadEl = root.querySelector('[data-role="txt-lead"]');
    this.txtSummaryEl = root.querySelector('[data-role="txt-summary"]');
  }

  /** 切换底部数据展示形态：bar（进度条模式）或 text（纯文本数据统计模式） */
  setStatsDisplayMode(mode) {
    const resolved = String(mode || '').trim().toLowerCase() === 'text' ? 'text' : 'bar';
    this.statsDisplayMode = resolved;
    if (this.rootEl) {
      this.rootEl.dataset.statsMode = resolved;
    }
  }

  /** 切换全屏五档画面缩放方式：cover（铺满全屏无黑边）或 contain（完整等比居中） */
  setStageFit(fit) {
    const resolved = String(fit || '').trim().toLowerCase() === 'contain' ? 'contain' : 'cover';
    const changed = this.stageFit !== resolved;
    this.stageFit = resolved;
    if (this.rootEl) {
      this.rootEl.dataset.stageFit = resolved;
    }
    if (changed && this.animMode === 'lottie' && this.adapter) {
      this.setAnimationMode('lottie', { ...this.animConfig, stageFit: resolved });
    }
  }

  /** 更新用户投票后的自定义播报配置 */
  setVoteConfig(cfg) {
    if (!cfg || typeof cfg !== 'object') {
      return;
    }
    this.voteConfig = {
      ...DEFAULT_VOTE_CONFIG,
      ...this.voteConfig,
      ...cfg
    };
    const pos = ['bottom-center', 'bottom-left', 'bottom-right', 'top-center'].includes(this.voteConfig.position)
      ? this.voteConfig.position
      : 'bottom-center';
    if (this.voteFeedEl) {
      this.voteFeedEl.dataset.pos = pos;
      if (this.voteConfig.enabled === false) {
        this.clearVoteToasts();
      }
    }
  }

  pushVoteNotification(voter, statePayload) {
    if (!voter || !this.voteFeedEl || this.voteConfig.enabled === false) {
      return;
    }
    const sig = `${voter.timestamp || ''}|${voter.username || ''}|${voter.keyword || ''}|${voter.hits || 1}`;
    if (voter.timestamp && sig === this.lastVoterSignature) {
      return;
    }
    this.lastVoterSignature = sig;

    const segments = buildVoteDisplaySegments(voter, statePayload, this.voteConfig);
    if (segments.length === 0) {
      return;
    }

    const maxItems = Math.max(1, Math.min(8, Number(this.voteConfig.maxItems) || 3));
    while (this.activeVoteToasts.size >= maxItems) {
      const oldest = this.voteFeedEl.firstElementChild;
      if (!oldest) break;
      this.removeVoteToast(oldest);
    }

    const side = String(voter.side || '').toUpperCase();
    const toast = document.createElement('div');
    toast.className = 'pk-vote-toast';
    if (side === 'A') {
      toast.classList.add('is-side-a');
    } else if (side === 'B') {
      toast.classList.add('is-side-b');
    }

    for (const seg of segments) {
      if (seg.kind === 'user') {
        const span = document.createElement('span');
        span.className = 'pk-vote-toast__user';
        span.textContent = seg.value;
        toast.appendChild(span);
      } else if (seg.kind === 'keyword') {
        const span = document.createElement('span');
        span.className = 'pk-vote-toast__keyword';
        span.textContent = seg.value;
        toast.appendChild(span);
      } else {
        toast.appendChild(document.createTextNode(seg.value));
      }
    }

    this.voteFeedEl.appendChild(toast);
    this.activeVoteToasts.add(toast);

    const durationMs = Math.max(1500, Math.min(20000, Number(this.voteConfig.durationMs) || 4500));
    toast._leaveTimer = window.setTimeout(() => {
      toast.classList.add('is-leaving');
      toast.addEventListener('animationend', () => this.removeVoteToast(toast), { once: true });
      toast._hardRemoveTimer = window.setTimeout(() => this.removeVoteToast(toast), 380);
    }, durationMs);
  }

  removeVoteToast(el) {
    if (el._leaveTimer) {
      window.clearTimeout(el._leaveTimer);
      el._leaveTimer = null;
    }
    if (el._hardRemoveTimer) {
      window.clearTimeout(el._hardRemoveTimer);
      el._hardRemoveTimer = null;
    }
    this.activeVoteToasts.delete(el);
    if (el.parentNode) {
      el.parentNode.removeChild(el);
    }
  }

  clearVoteToasts() {
    for (const el of Array.from(this.activeVoteToasts)) {
      this.removeVoteToast(el);
    }
  }

  reportDiagnostic(message) {
    this.lastError = message || '';
    if (!this.diagEl) {
      return;
    }
    if (this.lastError && this.debugMode) {
      this.diagEl.textContent = this.lastError;
      this.diagEl.title = this.lastError;
      this.diagEl.hidden = false;
    } else {
      this.diagEl.textContent = '';
      this.diagEl.hidden = true;
    }
  }

  /** 动态切换动画渲染适配器（css / lottie / frames） */
  setAnimationMode(mode, config = {}) {
    const normalized = String(mode || 'css').trim().toLowerCase();
    const resolvedMode = ['css', 'lottie', 'frames'].includes(normalized) ? normalized : 'css';

    if (this.adapter) {
      this.adapter.destroy();
      this.adapter = null;
    }

    // 切换或重新配置素材时刷新扫描缓存，确保新拖入的文件即时生效
    cachedScannedAssetsPromise = null;

    this.animMode = resolvedMode;
    this.animConfig = config || {};
    this.rootEl.dataset.animMode = resolvedMode;
    this.reportDiagnostic('');

    const adapterOptions = {
      ...this.animConfig,
      stageFit: this.stageFit,
      onError: (msg) => this.reportDiagnostic(msg),
      onLoaded: () => this.reportDiagnostic('')
    };

    if (resolvedMode === 'lottie') {
      this.adapter = new LottiePkAdapter(adapterOptions);
    } else if (resolvedMode === 'frames') {
      this.adapter = new FrameSequencePkAdapter(adapterOptions);
    } else {
      this.adapter = new CssPkAdapter();
    }

    this.adapter.mount(this.adapterMountEl);
    this.adapter.setState(this.currentState, this.lastPayload);
  }

  /** 处理后端推送的 PK_STATE_CHANGE 事件 */
  update(data) {
    if (!data || typeof data !== 'object') {
      return;
    }

    const prevCountA = Number(this.lastPayload.countA ?? 0);
    const prevCountB = Number(this.lastPayload.countB ?? 0);

    const keywordA = String(data.keywordA ?? this.lastPayload.keywordA ?? 'A') || 'A';
    const keywordB = String(data.keywordB ?? this.lastPayload.keywordB ?? 'B') || 'B';
    const countA = Math.max(0, Number(data.countA ?? 0));
    const countB = Math.max(0, Number(data.countB ?? 0));
    const total = countA + countB;

    const ratioA = typeof data.ratioA === 'number'
      ? clampRatio(data.ratioA)
      : (total === 0 ? 0.5 : countA / total);
    const ratioB = typeof data.ratioB === 'number'
      ? clampRatio(data.ratioB)
      : (total === 0 ? 0.5 : countB / total);

    const nextState = clampState(data.currentState ?? 3);

    this.lastPayload = {
      ...data,
      keywordA,
      keywordB,
      countA,
      countB,
      ratioA,
      ratioB,
      currentState: nextState
    };

    for (let s = 1; s <= 5; s += 1) {
      this.rootEl.classList.toggle(`state-${s}`, s === nextState);
    }
    this.currentState = nextState;
    this.rootEl.dataset.state = String(nextState);

    this.kwAEl.textContent = keywordA;
    this.kwBEl.textContent = keywordB;
    this.cntAEl.textContent = String(countA);
    this.cntBEl.textContent = String(countB);

    if (countA > prevCountA) {
      triggerBump(this.cntAEl);
    }
    if (countB > prevCountB) {
      triggerBump(this.cntBEl);
    }

    const pctA = Math.round(ratioA * 100);
    const pctB = 100 - pctA;
    this.ratioAEl.textContent = `${pctA}%`;
    this.ratioBEl.textContent = `${pctB}%`;

    const visualPctA = total === 0 ? 50 : Math.min(94, Math.max(6, ratioA * 100));
    this.fillAEl.style.width = `${visualPctA.toFixed(1)}%`;
    this.fillBEl.style.width = `${(100 - visualPctA).toFixed(1)}%`;
    this.sparkEl.style.left = `${visualPctA.toFixed(1)}%`;

    const headline = formatStateHeadline(nextState, keywordA, keywordB);
    this.statusPillEl.textContent = headline;

    // 同步纯文本统计视图
    this.txtKwAEl.textContent = keywordA;
    this.txtKwBEl.textContent = keywordB;
    this.txtCntAEl.textContent = String(countA);
    this.txtCntBEl.textContent = String(countB);
    this.txtPctAEl.textContent = `${pctA}%`;
    this.txtPctBEl.textContent = `${pctB}%`;

    const diff = countA - countB;
    if (diff > 0) {
      this.txtLeadEl.textContent = `${keywordA} +${diff}`;
    } else if (diff < 0) {
      this.txtLeadEl.textContent = `${keywordB} +${Math.abs(diff)}`;
    } else {
      this.txtLeadEl.textContent = '平局';
    }
    this.txtSummaryEl.textContent = `总投票 ${total} · ${headline}`;

    if (data.lastVoter && typeof data.lastVoter === 'object') {
      this.pushVoteNotification(data.lastVoter, this.lastPayload);
    }

    if (this.adapter) {
      this.adapter.setState(nextState, this.lastPayload);
    }
  }

  destroy() {
    this.clearVoteToasts();
    if (this.adapter) {
      this.adapter.destroy();
      this.adapter = null;
    }
  }
}

function clampState(value) {
  const n = Math.round(Number(value));
  if (Number.isNaN(n)) {
    return 3;
  }
  return Math.min(5, Math.max(1, n));
}

function clampRatio(value) {
  const n = Number(value);
  if (Number.isNaN(n)) {
    return 0.5;
  }
  return Math.min(1, Math.max(0, n));
}

function formatStateHeadline(state, keywordA, keywordB) {
  switch (state) {
    case 1: return `${keywordA} 绝对优势！`;
    case 2: return `${keywordA} 领先`;
    case 4: return `${keywordB} 领先`;
    case 5: return `${keywordB} 绝对优势！`;
    default: return STATE_LABELS[3];
  }
}

function triggerBump(el) {
  el.classList.remove('is-bumped');
  void el.offsetWidth;
  el.classList.add('is-bumped');
}
