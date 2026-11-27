/**
 * 挂件 4：网易云音乐正在播放卡片（NetEase Music Card Widget）
 *
 * - 响应 MUSIC_UPDATE 事件，展示专辑封面、黑胶唱片旋转动画（随 isPlaying 启停）、歌名/歌手/专辑
 * - 实时进度条 + 播放态平滑秒级插值推进
 * - 切歌时触发淡入/划入动效，支持可选歌词滚动行（超宽自动平滑横向滚动）
 */
export class MusicWidget {
  constructor(container) {
    this.container = container;
    this.state = {
      songName: '',
      artist: '',
      album: '',
      coverUrl: '',
      duration: 0,
      progress: 0,
      isPlaying: false,
      lyric: ''
    };
    this.lastTrackSignature = '';
    this.lastLyric = '';
    this.renderedCoverUrl = '';
    this.switchAnimTimer = null;
    this.progressTimer = null;

    this.renderSkeleton();
    this.startProgressInterpolation();
  }

  renderSkeleton() {
    this.container.innerHTML = '';
    const card = document.createElement('section');
    card.className = 'music-card is-empty';
    card.setAttribute('aria-label', '网易云音乐正在播放');
    card.innerHTML = `
      <div class="music-card__disc-wrap">
        <div class="music-card__vinyl">
          <div class="music-card__cover-fallback" data-role="cover-box">♪</div>
          <span class="music-card__spindle" aria-hidden="true"></span>
        </div>
        <svg class="music-card__arm" viewBox="0 0 24 36" aria-hidden="true">
          <circle cx="18" cy="6" r="4" fill="#e2e8f0" />
          <path d="M18 6 L12 24 L8 30" stroke="#cbd5e1" stroke-width="2.4" stroke-linecap="round" fill="none" />
          <circle cx="8" cy="30" r="2.2" fill="#f43f5e" />
        </svg>
      </div>
      <div class="music-card__info">
        <div class="music-card__top-row">
          <div class="music-card__song" data-role="song">等待播放音乐…</div>
          <div class="music-card__eq" aria-hidden="true">
            <span></span><span></span><span></span>
          </div>
        </div>
        <div class="music-card__artist" data-role="artist">网易云音乐监听就绪</div>
        <div class="music-card__progress-wrap">
          <div class="music-card__progress-track">
            <div class="music-card__progress-fill" data-role="progress-fill"></div>
          </div>
          <div class="music-card__times">
            <span data-role="time-cur">00:00</span>
            <span data-role="time-total">00:00</span>
          </div>
        </div>
        <div class="music-card__lyric-box" data-role="lyric-box">
          <span class="music-card__lyric-text" data-role="lyric-text"></span>
        </div>
      </div>
    `;
    this.container.appendChild(card);

    this.cardEl = card;
    this.coverBoxEl = card.querySelector('[data-role="cover-box"]');
    this.songEl = card.querySelector('[data-role="song"]');
    this.artistEl = card.querySelector('[data-role="artist"]');
    this.progressFillEl = card.querySelector('[data-role="progress-fill"]');
    this.timeCurEl = card.querySelector('[data-role="time-cur"]');
    this.timeTotalEl = card.querySelector('[data-role="time-total"]');
    this.lyricBoxEl = card.querySelector('[data-role="lyric-box"]');
    this.lyricTextEl = card.querySelector('[data-role="lyric-text"]');
  }

  /** 处理后端推送的 MUSIC_UPDATE 事件 */
  update(data) {
    if (!data || typeof data !== 'object') {
      return;
    }

    const songName = String(data.songName ?? '').trim();
    const artist = String(data.artist ?? '').trim();
    const album = String(data.album ?? '').trim();
    const coverUrl = String(data.coverUrl ?? '').trim();
    const duration = Math.max(0, Math.floor(Number(data.duration) || 0));
    const progress = Math.max(0, Math.floor(Number(data.progress) || 0));
    const isPlaying = Boolean(data.isPlaying);
    const lyric = String(data.lyric ?? '').trim();

    const trackSignature = `${songName}||${artist}`;
    const trackChanged = Boolean(songName) && trackSignature !== this.lastTrackSignature;

    this.state = {
      songName,
      artist,
      album,
      coverUrl,
      duration,
      progress: duration > 0 ? Math.min(progress, duration) : progress,
      isPlaying,
      lyric
    };

    const hasSong = Boolean(songName);
    this.cardEl.classList.toggle('is-empty', !hasSong);
    this.cardEl.classList.toggle('is-playing', hasSong && isPlaying);

    if (!hasSong) {
      this.songEl.textContent = '等待播放音乐…';
      this.artistEl.textContent = '网易云音乐监听就绪';
      this.renderCover('');
      this.renderProgress(0, 0);
      this.renderLyric('');
      return;
    }

    this.songEl.textContent = songName;
    this.artistEl.textContent = album ? `${artist || '未知歌手'} · ${album}` : (artist || '未知歌手');

    if (trackChanged || coverUrl !== this.renderedCoverUrl) {
      this.renderCover(coverUrl);
    }

    if (trackChanged) {
      this.lastTrackSignature = trackSignature;
      this.triggerSwitchAnimation();
    }

    this.renderProgress(this.state.progress, this.state.duration);
    this.renderLyric(lyric);
  }

  renderCover(coverUrl) {
    this.renderedCoverUrl = coverUrl;
    if (coverUrl && /^https?:\/\//i.test(coverUrl)) {
      const img = document.createElement('img');
      img.className = 'music-card__cover';
      img.src = coverUrl;
      img.alt = this.state.songName || 'Album Cover';
      img.referrerPolicy = 'no-referrer';
      img.addEventListener('error', () => {
        this.renderFallbackCover();
      }, { once: true });
      this.coverBoxEl.replaceWith(img);
      this.coverBoxEl = img;
    } else {
      this.renderFallbackCover();
    }
  }

  renderFallbackCover() {
    if (this.coverBoxEl && this.coverBoxEl.classList.contains('music-card__cover-fallback')) {
      return;
    }
    const fallback = document.createElement('div');
    fallback.className = 'music-card__cover-fallback';
    fallback.textContent = '♪';
    if (this.coverBoxEl) {
      this.coverBoxEl.replaceWith(fallback);
    }
    this.coverBoxEl = fallback;
  }

  renderProgress(progress, duration) {
    const safeProgress = duration > 0 ? Math.min(progress, duration) : Math.max(0, progress);
    const ratio = duration > 0 ? (safeProgress / duration) * 100 : 0;
    this.progressFillEl.style.width = `${Math.min(100, Math.max(0, ratio)).toFixed(1)}%`;
    this.timeCurEl.textContent = formatMmSs(safeProgress);
    this.timeTotalEl.textContent = formatMmSs(duration);
  }

  renderLyric(lyric) {
    if (!lyric) {
      this.lyricBoxEl.classList.remove('has-lyric');
      this.lyricTextEl.textContent = '';
      this.lyricTextEl.classList.remove('is-marquee');
      this.lastLyric = '';
      return;
    }

    this.lyricBoxEl.classList.add('has-lyric');
    if (lyric === this.lastLyric) {
      return;
    }
    this.lastLyric = lyric;
    this.lyricTextEl.classList.remove('is-marquee');
    this.lyricTextEl.textContent = lyric;

    this.lyricTextEl.style.animation = 'none';
    void this.lyricTextEl.offsetWidth;
    this.lyricTextEl.style.animation = '';

    window.requestAnimationFrame(() => {
      if (this.lyricTextEl.scrollWidth > this.lyricBoxEl.clientWidth + 6) {
        this.lyricTextEl.classList.add('is-marquee');
      }
    });
  }

  triggerSwitchAnimation() {
    this.cardEl.classList.remove('is-switching');
    void this.cardEl.offsetWidth;
    this.cardEl.classList.add('is-switching');
    if (this.switchAnimTimer !== null) {
      window.clearTimeout(this.switchAnimTimer);
    }
    this.switchAnimTimer = window.setTimeout(() => {
      this.cardEl.classList.remove('is-switching');
      this.switchAnimTimer = null;
    }, 520);
  }

  startProgressInterpolation() {
    this.progressTimer = window.setInterval(() => {
      if (!this.state.isPlaying || !this.state.songName) {
        return;
      }
      if (this.state.duration > 0 && this.state.progress >= this.state.duration) {
        return;
      }
      this.state.progress += 1;
      this.renderProgress(this.state.progress, this.state.duration);
    }, 1000);
  }

  destroy() {
    if (this.progressTimer !== null) {
      window.clearInterval(this.progressTimer);
      this.progressTimer = null;
    }
    if (this.switchAnimTimer !== null) {
      window.clearTimeout(this.switchAnimTimer);
      this.switchAnimTimer = null;
    }
  }
}

function formatMmSs(totalSeconds) {
  const safe = Math.max(0, Math.floor(Number(totalSeconds) || 0));
  const minutes = String(Math.floor(safe / 60)).padStart(2, '0');
  const seconds = String(safe % 60).padStart(2, '0');
  return `${minutes}:${seconds}`;
}
