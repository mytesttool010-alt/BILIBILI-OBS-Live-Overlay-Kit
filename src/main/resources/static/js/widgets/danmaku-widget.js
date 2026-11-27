/**
 * 挂件 2：直播弹幕墙 / 横向滚动弹幕（Danmaku Widget）
 *
 * - 支持 4 套主题：transparent（透明背景）、neon（霓虹气泡）、minimal（极简文字）、pixel（像素风）
 * - 支持 2 种排版模式：wall（纵向弹幕墙）与 scroll（横向滚动多泳道弹幕）
 * - 内置弹幕缓冲队列 + 同屏上限保护 + 滑出/超时自动 DOM 清理，防止高能时刻爆屏卡顿
 * - 对 isGift === true 或高 badgeLevel（>= 15）弹幕启用高亮边框与专属进场动效
 */
const VALID_THEMES = new Set(['transparent', 'neon', 'minimal', 'pixel']);
const VALID_MODES = new Set(['wall', 'scroll']);

export class DanmakuWidget {
  constructor(container, options = {}) {
    this.container = container;
    this.theme = VALID_THEMES.has(options.theme) ? options.theme : 'neon';
    this.mode = VALID_MODES.has(options.mode) ? options.mode : 'wall';
    this.maxOnScreen = options.maxOnScreen ?? (this.mode === 'scroll' ? 24 : 12);
    this.maxQueueSize = options.maxQueueSize ?? 100;
    this.itemLifetimeMs = options.itemLifetimeMs ?? 12000;
    this.highBadgeThreshold = options.highBadgeThreshold ?? 15;
    this.drainIntervalMs = options.drainIntervalMs ?? 90;

    this.queue = [];
    this.activeNodes = new Set();
    this.laneFreeAt = [0, 0, 0, 0, 0, 0];
    this.lastDrainAt = 0;
    this.rafId = null;

    this.renderSkeleton();
  }

  renderSkeleton() {
    this.container.innerHTML = '';
    const stage = document.createElement('section');
    stage.className = `danmaku-stage theme-${this.theme} mode-${this.mode}`;
    stage.setAttribute('aria-label', '直播弹幕');
    this.container.appendChild(stage);
    this.stageEl = stage;
    this.syncSlotModeClass();
  }

  setTheme(nextTheme) {
    const normalized = String(nextTheme || '').trim().toLowerCase();
    if (!VALID_THEMES.has(normalized)) {
      return;
    }
    this.stageEl.classList.remove(`theme-${this.theme}`);
    this.theme = normalized;
    this.stageEl.classList.add(`theme-${this.theme}`);
  }

  setMode(nextMode) {
    const normalized = String(nextMode || '').trim().toLowerCase();
    if (!VALID_MODES.has(normalized) || normalized === this.mode) {
      return;
    }
    this.clearAll();
    this.stageEl.classList.remove(`mode-${this.mode}`);
    this.mode = normalized;
    this.maxOnScreen = this.mode === 'scroll' ? 24 : 12;
    this.stageEl.classList.add(`mode-${this.mode}`);
    this.syncSlotModeClass();
  }

  syncSlotModeClass() {
    if (this.container) {
      this.container.classList.toggle('is-scroll-mode', this.mode === 'scroll');
    }
  }

  /** 将新收到的 DANMAKU_MESSAGE 压入缓冲队列 */
  push(data) {
    if (!data || typeof data !== 'object') {
      return;
    }
    const content = String(data.content ?? '').trim();
    const isGift = Boolean(data.isGift);
    if (!content && !isGift) {
      return;
    }

    // 队列满时优先丢弃最旧的普通弹幕，尽量保留礼物与高能弹幕
    if (this.queue.length >= this.maxQueueSize) {
      const dropIndex = this.queue.findIndex((item) => !item.isGift);
      this.queue.splice(dropIndex >= 0 ? dropIndex : 0, 1);
    }

    this.queue.push({
      userId: String(data.userId ?? ''),
      username: String(data.username || '匿名观众'),
      userAvatar: String(data.userAvatar ?? ''),
      content: content || '送出了一份礼物',
      badgeName: String(data.badgeName ?? ''),
      badgeLevel: Math.max(0, Number(data.badgeLevel) || 0),
      isGift
    });

    this.scheduleDrain();
  }

  scheduleDrain() {
    if (this.rafId !== null) {
      return;
    }
    const step = (now) => {
      this.rafId = null;
      if (this.queue.length === 0) {
        return;
      }
      if (now - this.lastDrainAt >= this.drainIntervalMs) {
        // 高并发下每次最多渲染 2 条以保持 60fps 流畅度
        const burst = this.queue.length > 20 ? 2 : 1;
        for (let i = 0; i < burst && this.queue.length > 0; i += 1) {
          this.renderNext(this.queue.shift());
        }
        this.lastDrainAt = now;
      }
      if (this.queue.length > 0) {
        this.rafId = window.requestAnimationFrame(step);
      }
    };
    this.rafId = window.requestAnimationFrame(step);
  }

  renderNext(item) {
    this.enforceMaxOnScreen();

    const el = this.buildItemElement(item);
    this.activeNodes.add(el);

    if (this.mode === 'scroll') {
      const durationSec = item.isGift ? 10.5 : (8 + Math.random() * 2.6);
      const laneIndex = this.pickScrollLane();
      el.style.top = `${14 + laneIndex * 54}px`;
      el.style.setProperty('--scroll-duration', `${durationSec.toFixed(2)}s`);
      this.stageEl.appendChild(el);

      const cleanup = () => this.removeNode(el);
      el.addEventListener('animationend', cleanup, { once: true });
      el._cleanupTimer = window.setTimeout(cleanup, Math.ceil((durationSec + 0.6) * 1000));
    } else {
      this.stageEl.appendChild(el);
      const lifetime = item.isGift ? this.itemLifetimeMs + 4000 : this.itemLifetimeMs;
      el._cleanupTimer = window.setTimeout(() => this.fadeOutAndRemove(el), lifetime);
    }
  }

  buildItemElement(item) {
    const el = document.createElement('article');
    el.className = 'danmaku-item';
    if (item.isGift) {
      el.classList.add('is-gift');
    } else if (item.badgeLevel >= this.highBadgeThreshold) {
      el.classList.add('is-high-badge');
    }

    // 头像（支持图片 URL 及首字降级占位）
    const avatarWrap = document.createElement('div');
    avatarWrap.className = 'danmaku-item__avatar';
    const initial = item.username.slice(0, 1).toUpperCase() || '★';
    if (item.userAvatar && /^https?:\/\//i.test(item.userAvatar)) {
      const img = document.createElement('img');
      img.src = item.userAvatar;
      img.alt = item.username;
      img.referrerPolicy = 'no-referrer';
      img.addEventListener('error', () => {
        avatarWrap.textContent = initial;
      }, { once: true });
      avatarWrap.appendChild(img);
    } else {
      avatarWrap.textContent = initial;
    }

    const body = document.createElement('div');
    body.className = 'danmaku-item__body';

    const meta = document.createElement('div');
    meta.className = 'danmaku-item__meta';

    if (item.isGift) {
      const giftTag = document.createElement('span');
      giftTag.className = 'danmaku-item__gift-tag';
      giftTag.textContent = '★ 礼物高能';
      meta.appendChild(giftTag);
    }

    if (item.badgeName || item.badgeLevel > 0) {
      const badge = document.createElement('span');
      badge.className = 'danmaku-item__badge';
      const badgeTitle = document.createElement('span');
      badgeTitle.textContent = item.badgeName || '粉丝';
      badge.appendChild(badgeTitle);
      if (item.badgeLevel > 0) {
        const lvl = document.createElement('span');
        lvl.className = 'danmaku-item__badge-lvl';
        lvl.textContent = `Lv.${item.badgeLevel}`;
        badge.appendChild(lvl);
      }
      meta.appendChild(badge);
    }

    const userEl = document.createElement('span');
    userEl.className = 'danmaku-item__user';
    userEl.textContent = item.username;
    meta.appendChild(userEl);

    const contentEl = document.createElement('div');
    contentEl.className = 'danmaku-item__content';
    contentEl.textContent = item.content;

    body.appendChild(meta);
    body.appendChild(contentEl);
    el.appendChild(avatarWrap);
    el.appendChild(body);
    return el;
  }

  pickScrollLane() {
    const now = Date.now();
    let bestLane = 0;
    let earliestTime = Infinity;
    for (let i = 0; i < this.laneFreeAt.length; i += 1) {
      if (this.laneFreeAt[i] <= now) {
        bestLane = i;
        break;
      }
      if (this.laneFreeAt[i] < earliestTime) {
        earliestTime = this.laneFreeAt[i];
        bestLane = i;
      }
    }
    this.laneFreeAt[bestLane] = now + 2200;
    return bestLane;
  }

  enforceMaxOnScreen() {
    while (this.activeNodes.size >= this.maxOnScreen) {
      const oldest = this.stageEl.firstElementChild;
      if (!oldest) {
        break;
      }
      this.removeNode(oldest);
    }
  }

  fadeOutAndRemove(el) {
    if (!this.activeNodes.has(el)) {
      return;
    }
    el.classList.add('is-leaving');
    el.addEventListener('animationend', () => this.removeNode(el), { once: true });
    window.setTimeout(() => this.removeNode(el), 400);
  }

  removeNode(el) {
    if (el._cleanupTimer) {
      window.clearTimeout(el._cleanupTimer);
      el._cleanupTimer = null;
    }
    this.activeNodes.delete(el);
    if (el.parentNode) {
      el.parentNode.removeChild(el);
    }
  }

  clearAll() {
    this.queue = [];
    for (const node of Array.from(this.activeNodes)) {
      this.removeNode(node);
    }
  }

  destroy() {
    if (this.rafId !== null) {
      window.cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
    this.clearAll();
  }
}
