/**
 * 挂件 1：数字时钟 & 倒计时 / 正计时器（Timer Widget）
 *
 * 响应事件：TIMER_UPDATE / TIMER_FINISHED
 * 支持实时系统时钟、倒计时/正计时大字号显示、归零闪烁提醒与可选提示音。
 */
export class TimerWidget {
  constructor(container, options = {}) {
    this.container = container;
    this.soundEnabled = options.soundEnabled !== false;
    this.lastServerClockAt = 0;
    this.endedResetTimer = null;
    this.localClockTimer = null;
    this.audioContext = null;

    // 仅以服务端下发的 clockFormat 与 timeZone 作为本地兜底时钟唯一依据
    this.clockFormat = 'HH:mm:ss';
    this.timeZone = 'Asia/Shanghai';

    this.renderSkeleton();
    this.startLocalClockFallback();
  }

  renderSkeleton() {
    this.container.innerHTML = '';
    const card = document.createElement('section');
    card.className = 'timer-card';
    card.setAttribute('aria-label', '计时器与数字时钟');
    card.innerHTML = `
      <div class="timer-card__header">
        <div class="timer-card__clock">
          <span class="timer-card__clock-dot" aria-hidden="true"></span>
          <span class="timer-card__clock-text">--:--:--</span>
        </div>
        <span class="timer-card__badge">COUNTDOWN</span>
      </div>
      <div class="timer-card__digits">00:00:00</div>
      <div class="timer-card__footer">
        <span class="timer-card__state">
          <span class="timer-card__state-pip" aria-hidden="true"></span>
          <span class="timer-card__state-label">已暂停</span>
        </span>
        <span class="timer-card__tz">Asia/Shanghai</span>
      </div>
      <div class="timer-card__alert-banner">⏰ 倒计时已结束</div>
    `;
    this.container.appendChild(card);

    this.cardEl = card;
    this.clockTextEl = card.querySelector('.timer-card__clock-text');
    this.badgeEl = card.querySelector('.timer-card__badge');
    this.digitsEl = card.querySelector('.timer-card__digits');
    this.stateLabelEl = card.querySelector('.timer-card__state-label');
    this.tzEl = card.querySelector('.timer-card__tz');
  }

  /** 处理后端推送的 TIMER_UPDATE 数据 */
  update(data) {
    if (!data || typeof data !== 'object') {
      return;
    }

    if (typeof data.clockFormat === 'string' && data.clockFormat.trim()) {
      this.clockFormat = data.clockFormat.trim();
    }
    if (typeof data.timeZone === 'string' && data.timeZone.trim()) {
      this.timeZone = data.timeZone.trim();
      this.tzEl.textContent = this.timeZone;
    }

    if (typeof data.sysTime === 'string' && data.sysTime.trim()) {
      this.clockTextEl.textContent = data.sysTime;
      this.lastServerClockAt = Date.now();
    }

    const mode = String(data.timerMode || 'COUNTDOWN').toUpperCase();
    const remainingSeconds = Number(data.remainingSeconds ?? 0);
    const formatted = typeof data.formattedTimer === 'string' && data.formattedTimer
      ? data.formattedTimer
      : formatDuration(remainingSeconds);
    const isRunning = Boolean(data.isRunning);

    this.badgeEl.textContent = mode === 'COUNTUP' ? 'COUNTUP 正计时' : 'COUNTDOWN 倒计时';
    this.digitsEl.textContent = formatted;
    this.stateLabelEl.textContent = isRunning ? '运行中' : '已暂停';

    this.cardEl.classList.toggle('is-running', isRunning);
    this.cardEl.classList.toggle('is-countup', mode === 'COUNTUP');
    this.cardEl.classList.toggle(
      'is-warning',
      mode === 'COUNTDOWN' && isRunning && remainingSeconds > 0 && remainingSeconds <= 10
    );

    if (data.timerEnded === true) {
      this.triggerFinishedAlert();
    } else if (remainingSeconds > 0 || isRunning) {
      this.clearFinishedAlert();
    }
  }

  /** 处理 TIMER_FINISHED 归零提醒事件 */
  onTimerFinished(data) {
    if (data) {
      this.update({ ...data, timerEnded: true });
    } else {
      this.triggerFinishedAlert();
    }
  }

  triggerFinishedAlert() {
    this.cardEl.classList.remove('is-ended');
    // 强制重排以重新触发闪烁与抖动动画
    void this.cardEl.offsetWidth;
    this.cardEl.classList.add('is-ended');

    if (this.soundEnabled) {
      this.playChime();
    }

    if (this.endedResetTimer !== null) {
      window.clearTimeout(this.endedResetTimer);
    }
    this.endedResetTimer = window.setTimeout(() => {
      this.clearFinishedAlert();
    }, 8000);
  }

  clearFinishedAlert() {
    this.cardEl.classList.remove('is-ended');
    if (this.endedResetTimer !== null) {
      window.clearTimeout(this.endedResetTimer);
      this.endedResetTimer = null;
    }
  }

  setSoundEnabled(enabled) {
    this.soundEnabled = Boolean(enabled);
  }

  /** 使用 Web Audio API 合成轻提示音（零外部音频依赖，自动兼容浏览器静音策略） */
  playChime() {
    const AudioCtx = window.AudioContext || window.webkitAudioContext;
    if (!AudioCtx) {
      return;
    }
    try {
      if (!this.audioContext) {
        this.audioContext = new AudioCtx();
      }
      const ctx = this.audioContext;
      if (ctx.state === 'suspended') {
        ctx.resume().catch(() => {});
      }
      const now = ctx.currentTime;
      const notes = [880, 1174.66, 1318.51];
      notes.forEach((freq, idx) => {
        const osc = ctx.createOscillator();
        const gain = ctx.createGain();
        osc.type = 'triangle';
        osc.frequency.setValueAtTime(freq, now + idx * 0.14);
        gain.gain.setValueAtTime(0.0001, now + idx * 0.14);
        gain.gain.exponentialRampToValueAtTime(0.14, now + idx * 0.14 + 0.03);
        gain.gain.exponentialRampToValueAtTime(0.0001, now + idx * 0.14 + 0.32);
        osc.connect(gain);
        gain.connect(ctx.destination);
        osc.start(now + idx * 0.14);
        osc.stop(now + idx * 0.14 + 0.35);
      });
    } catch (_) {
      // 忽略 OBS / 浏览器音频策略拦截
    }
  }

  /** 后端未启动倒计时推流时，仅依据 clockFormat 与 timeZone 保持本地自然走字 */
  startLocalClockFallback() {
    const tick = () => {
      if (Date.now() - this.lastServerClockAt > 1800) {
        this.clockTextEl.textContent = formatClockByPattern(new Date(), {
          clockFormat: this.clockFormat,
          timeZone: this.timeZone
        });
      }
    };
    tick();
    this.localClockTimer = window.setInterval(tick, 1000);
  }

  destroy() {
    this.clearFinishedAlert();
    if (this.localClockTimer !== null) {
      window.clearInterval(this.localClockTimer);
      this.localClockTimer = null;
    }
    if (this.audioContext && this.audioContext.close) {
      this.audioContext.close().catch(() => {});
      this.audioContext = null;
    }
  }
}

/**
 * 使用 Intl.DateTimeFormat 拆分目标时区的年月日时分秒，并按 Java DateTimeFormatter 风格
 * 模板（支持 yyyy/MM/dd/HH/hh/mm/ss/a 令牌并忽略单引号字面量）安全格式化，与后端保持完全一致。
 */
export function formatClockByPattern(date, config = {}) {
  const safeDate = date instanceof Date ? date : new Date();
  const rawFormat = typeof config.clockFormat === 'string' && config.clockFormat.trim()
    ? config.clockFormat.trim()
    : 'HH:mm:ss';
  const pattern = rawFormat.replace(/YYYY/g, 'yyyy').replace(/DD/g, 'dd');

  const parts = extractDateParts(safeDate, config.timeZone);
  const hour24 = Number(parts.hour24);
  const hour12 = hour24 % 12 === 0 ? 12 : hour24 % 12;
  const hourK = hour24 % 12;
  const hourk = hour24 === 0 ? 24 : hour24;
  const ampm = hour24 >= 12 ? 'PM' : 'AM';

  const tokenValues = {
    yyyy: parts.year,
    yy: parts.year.slice(-2),
    MM: parts.month,
    M: String(Number(parts.month)),
    dd: parts.day,
    d: String(Number(parts.day)),
    HH: String(hour24).padStart(2, '0'),
    H: String(hour24),
    kk: String(hourk).padStart(2, '0'),
    k: String(hourk),
    hh: String(hour12).padStart(2, '0'),
    h: String(hour12),
    KK: String(hourK).padStart(2, '0'),
    K: String(hourK),
    mm: parts.minute,
    m: String(Number(parts.minute)),
    ss: parts.second,
    s: String(Number(parts.second)),
    a: ampm
  };

  let out = '';
  let i = 0;
  let inQuote = false;
  const tokenRegex = /^(yyyy|yy|MM|M|dd|d|HH|H|kk|k|hh|h|KK|K|mm|m|ss|s|a)/;

  while (i < pattern.length) {
    const ch = pattern[i];
    if (ch === '\'') {
      if (i + 1 < pattern.length && pattern[i + 1] === '\'') {
        out += '\'';
        i += 2;
      } else {
        inQuote = !inQuote;
        i += 1;
      }
      continue;
    }

    if (inQuote) {
      out += ch;
      i += 1;
      continue;
    }

    const match = tokenRegex.exec(pattern.slice(i));
    if (match) {
      const token = match[1];
      out += tokenValues[token];
      i += token.length;
    } else {
      out += ch;
      i += 1;
    }
  }

  return out;
}

function extractDateParts(date, timeZone) {
  const baseOptions = {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hourCycle: 'h23'
  };

  let formatter;
  try {
    formatter = new Intl.DateTimeFormat(
      'en-US',
      timeZone ? { ...baseOptions, timeZone } : baseOptions
    );
  } catch (_) {
    formatter = new Intl.DateTimeFormat('en-US', baseOptions);
  }

  const map = {};
  for (const part of formatter.formatToParts(date)) {
    if (part.type !== 'literal') {
      map[part.type] = part.value;
    }
  }

  const rawHour = Number(map.hour ?? date.getHours());
  const normalizedHour24 = Number.isFinite(rawHour) ? rawHour % 24 : date.getHours();

  return {
    year: String(map.year || date.getFullYear()).padStart(4, '0'),
    month: String(map.month || date.getMonth() + 1).padStart(2, '0'),
    day: String(map.day || date.getDate()).padStart(2, '0'),
    hour24: String(normalizedHour24).padStart(2, '0'),
    minute: String(map.minute || date.getMinutes()).padStart(2, '0'),
    second: String(map.second || date.getSeconds()).padStart(2, '0')
  };
}

function formatDuration(totalSeconds) {
  const safe = Math.max(0, Math.floor(Number(totalSeconds) || 0));
  const hours = String(Math.floor(safe / 3600)).padStart(2, '0');
  const minutes = String(Math.floor((safe % 3600) / 60)).padStart(2, '0');
  const seconds = String(safe % 60).padStart(2, '0');
  return `${hours}:${minutes}:${seconds}`;
}
