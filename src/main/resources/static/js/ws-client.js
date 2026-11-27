/**
 * OBS Overlay WebSocket 通信客户端（js/ws-client.js）
 *
 * - 连接 ws://localhost:8080/ws/overlay（HTTP/HTTPS 托管时自动复用当前 host）
 * - 实现指数退避自动重连 + 定时心跳检测 + 状态指示器更新
 * - 解析统一 JSON 信封 { event, timestamp, data } 并分发给已注册的挂件处理器
 */
export class OverlayWebSocketClient {
  constructor(options = {}) {
    this.url = options.url || resolveDefaultWsUrl();
    this.initialRetryDelayMs = options.initialRetryDelayMs ?? 1000;
    this.maxRetryDelayMs = options.maxRetryDelayMs ?? 30000;
    this.backoffFactor = options.backoffFactor ?? 1.8;
    this.heartbeatIntervalMs = options.heartbeatIntervalMs ?? 25000;
    this.debugMode = Boolean(options.debugMode);
    this.statusEl = options.statusEl || document.getElementById('ws-status-indicator');
    this.onConnectedCallback = typeof options.onConnected === 'function' ? options.onConnected : null;

    this.listeners = new Map();
    this.socket = null;
    this.retryAttempt = 0;
    this.retryTimer = null;
    this.heartbeatTimer = null;
    this.autoHideTimer = null;
    this.closedManually = false;
  }

  /** 注册指定事件类型（如 TIMER_UPDATE / DANMAKU_MESSAGE / PK_STATE_CHANGE / MUSIC_UPDATE）回调 */
  on(eventType, handler) {
    if (!eventType || typeof handler !== 'function') {
      return () => {};
    }
    if (!this.listeners.has(eventType)) {
      this.listeners.set(eventType, new Set());
    }
    this.listeners.get(eventType).add(handler);
    return () => this.off(eventType, handler);
  }

  off(eventType, handler) {
    const handlers = this.listeners.get(eventType);
    if (handlers) {
      handlers.delete(handler);
    }
  }

  connect() {
    this.closedManually = false;
    this.clearTimers();

    this.updateStatus(
      this.retryAttempt > 0 ? 'reconnecting' : 'connecting',
      this.retryAttempt > 0 ? `正在重连（第 ${this.retryAttempt} 次）…` : `正在连接 ${this.url}…`
    );

    let ws;
    try {
      ws = new WebSocket(this.url);
    } catch (error) {
      this.scheduleReconnect(`连接初始化失败: ${error.message}`);
      return;
    }

    this.socket = ws;

    ws.addEventListener('open', () => {
      if (this.socket !== ws) {
        return;
      }
      this.retryAttempt = 0;
      this.updateStatus('connected', 'OBS Overlay 已连接');
      this.startHeartbeat(ws);
      this.scheduleStatusAutoHide();
      if (this.onConnectedCallback) {
        this.onConnectedCallback();
      }
    });

    ws.addEventListener('message', (event) => {
      this.handleMessage(event.data);
    });

    ws.addEventListener('error', () => {
      if (this.socket !== ws) {
        return;
      }
      this.updateStatus('disconnected', '连接异常，准备重连…');
    });

    ws.addEventListener('close', () => {
      if (this.socket !== ws) {
        return;
      }
      this.stopHeartbeat();
      if (!this.closedManually) {
        this.scheduleReconnect('连接已断开');
      }
    });
  }

  disconnect() {
    this.closedManually = true;
    this.clearTimers();
    if (this.socket) {
      try {
        this.socket.close(1000, 'Manual close');
      } catch (_) {
        // ignore close error
      }
      this.socket = null;
    }
    this.updateStatus('disconnected', '已断开连接');
  }

  handleMessage(rawPayload) {
    if (typeof rawPayload !== 'string' || !rawPayload.trim()) {
      return;
    }
    let envelope;
    try {
      envelope = JSON.parse(rawPayload);
    } catch (error) {
      console.warn('[WSClient] 无法解析 JSON 消息:', error);
      return;
    }
    if (!envelope || typeof envelope.event !== 'string') {
      return;
    }
    const eventType = envelope.event;
    const data = envelope.data && typeof envelope.data === 'object' ? envelope.data : {};
    const timestamp = typeof envelope.timestamp === 'number' ? envelope.timestamp : Date.now();

    this.dispatch(eventType, data, timestamp);
    this.dispatch('*', { event: eventType, timestamp, data }, timestamp);
  }

  dispatch(eventType, data, timestamp) {
    const handlers = this.listeners.get(eventType);
    if (!handlers || handlers.size === 0) {
      return;
    }
    for (const handler of handlers) {
      try {
        handler(data, timestamp, eventType);
      } catch (error) {
        console.error(`[WSClient] 处理事件 ${eventType} 时发生异常:`, error);
      }
    }
  }

  startHeartbeat(ws) {
    this.stopHeartbeat();
    this.heartbeatTimer = window.setInterval(() => {
      if (ws.readyState !== WebSocket.OPEN) {
        return;
      }
      try {
        ws.send(JSON.stringify({ event: 'PING', timestamp: Date.now() }));
      } catch (_) {
        ws.close();
      }
    }, this.heartbeatIntervalMs);
  }

  stopHeartbeat() {
    if (this.heartbeatTimer !== null) {
      window.clearInterval(this.heartbeatTimer);
      this.heartbeatTimer = null;
    }
  }

  scheduleReconnect(reason) {
    this.clearTimers();
    this.retryAttempt += 1;
    const baseDelay = Math.min(
      this.maxRetryDelayMs,
      Math.round(this.initialRetryDelayMs * Math.pow(this.backoffFactor, this.retryAttempt - 1))
    );
    // 添加 ±15% 抖动防止重连风暴
    const jitter = Math.round(baseDelay * (Math.random() * 0.3 - 0.15));
    const delayMs = Math.max(500, baseDelay + jitter);
    const seconds = (delayMs / 1000).toFixed(1);

    this.updateStatus('reconnecting', `${reason}，${seconds}s 后自动重连 (#${this.retryAttempt})`);
    this.retryTimer = window.setTimeout(() => {
      this.retryTimer = null;
      this.connect();
    }, delayMs);
  }

  scheduleStatusAutoHide() {
    if (this.debugMode || !this.statusEl) {
      return;
    }
    if (this.autoHideTimer !== null) {
      window.clearTimeout(this.autoHideTimer);
    }
    this.autoHideTimer = window.setTimeout(() => {
      if (this.statusEl && this.statusEl.classList.contains('is-connected')) {
        this.statusEl.classList.add('is-auto-hidden');
      }
    }, 3000);
  }

  updateStatus(state, message) {
    if (!this.statusEl) {
      return;
    }
    if (this.autoHideTimer !== null) {
      window.clearTimeout(this.autoHideTimer);
      this.autoHideTimer = null;
    }
    this.statusEl.classList.remove('is-connected', 'is-connecting', 'is-reconnecting', 'is-disconnected', 'is-auto-hidden');
    this.statusEl.classList.add(`is-${state}`);
    const textEl = this.statusEl.querySelector('.ws-status__text');
    if (textEl) {
      textEl.textContent = message;
    }
  }

  clearTimers() {
    this.stopHeartbeat();
    if (this.retryTimer !== null) {
      window.clearTimeout(this.retryTimer);
      this.retryTimer = null;
    }
    if (this.autoHideTimer !== null) {
      window.clearTimeout(this.autoHideTimer);
      this.autoHideTimer = null;
    }
  }
}

function resolveDefaultWsUrl() {
  if (window.location && (window.location.protocol === 'http:' || window.location.protocol === 'https:')) {
    const scheme = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    return `${scheme}//${window.location.host}/ws/overlay`;
  }
  return 'ws://localhost:8080/ws/overlay';
}
