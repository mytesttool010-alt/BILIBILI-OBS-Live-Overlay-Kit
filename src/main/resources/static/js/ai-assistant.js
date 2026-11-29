/**
 * OBS船舵 · AI 智能操控副驾驶前端逻辑（纯原生 ES Module，零构建、零外部 CDN 依赖）
 *
 * 同时兼容：
 * - 独立单挂端口：http://localhost:3001/
 * - 主服务同源页面：http://localhost:8080/ai.html
 * - 8080 admin.html 内嵌 AI 标签页 iframe
 */

const SESSION_STORAGE_KEY = 'obs_ai_supabase_session_v1';
const DISABLED_SKILLS_STORAGE_KEY = 'obs_ai_disabled_skills_v1';

const PROVIDER_TEMPLATES = {
  openai: { provider: 'openai', modelId: 'gpt-4o-mini', baseUrl: '' },
  anthropic: { provider: 'anthropic', modelId: 'claude-3-5-sonnet-latest', baseUrl: '' },
  google: { provider: 'google', modelId: 'gemini-2.5-flash', baseUrl: '' },
  deepseek: { provider: 'openai-compatible', modelId: 'deepseek-chat', baseUrl: 'https://api.deepseek.com/v1' },
  siliconflow: { provider: 'openai-compatible', modelId: 'Qwen/Qwen2.5-72B-Instruct', baseUrl: 'https://api.siliconflow.cn/v1' },
  oneapi: { provider: 'openai-compatible', modelId: 'gpt-4o-mini', baseUrl: 'http://localhost:3000/v1' },
  ollama: { provider: 'openai-compatible', modelId: 'qwen2.5:7b', baseUrl: 'http://localhost:11434/v1' }
};

const state = {
  publicConfig: {
    supabaseUrl: '',
    supabasePublishableKey: '',
    supabaseConfigured: false,
    authRequired: false,
    defaultObsBackendUrl: 'http://localhost:8080'
  },
  session: null, // { access_token, refresh_token, expires_at, user: { id, email } }
  userConfig: null,
  configured: false,
  auditLogs: [],
  skills: [],
  skillsMeta: {},
  disabledSkillIds: new Set(),
  presets: [],
  chatHistory: [], // [{ role: 'user' | 'assistant', content: string }]
  threadId: generateThreadId(),
  streaming: false,
  abortController: null,
  authMode: 'signin',
  toastTimer: null
};

const $ = (id) => document.getElementById(id);

function generateThreadId() {
  if (window.crypto && typeof window.crypto.randomUUID === 'function') {
    return window.crypto.randomUUID();
  }
  return 'thread-' + Date.now() + '-' + Math.random().toString(16).slice(2, 10);
}

function escapeHtml(text) {
  return String(text ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function renderSimpleMarkdown(text) {
  const safe = escapeHtml(text || '');
  const lines = safe.split('\n');
  let html = '';
  let inList = false;

  for (const rawLine of lines) {
    const bullet = rawLine.match(/^\s*[-*•]\s+(.*)$/);
    const formatted = (bullet ? bullet[1] : rawLine)
      .replace(/`([^`]+)`/g, '<code>$1</code>')
      .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');

    if (bullet) {
      if (!inList) {
        html += '<ul>';
        inList = true;
      }
      html += `<li>${formatted}</li>`;
    } else {
      if (inList) {
        html += '</ul>';
        inList = false;
      }
      html += (html && !html.endsWith('</ul>') ? '<br>' : '') + formatted;
    }
  }
  if (inList) {
    html += '</ul>';
  }
  return html || '&nbsp;';
}

function showToast(message, isError = false) {
  const el = $('toast');
  if (!el) return;
  el.textContent = message;
  el.classList.toggle('is-error', Boolean(isError));
  el.classList.add('is-visible');
  if (state.toastTimer !== null) {
    window.clearTimeout(state.toastTimer);
  }
  state.toastTimer = window.setTimeout(() => el.classList.remove('is-visible'), 2600);
}

/* ============================================================================
 * Supabase Direct Auth REST Client（零外部 CDN，严格使用 Publishable Key）
 * ============================================================================ */

function loadSavedSession() {
  try {
    const raw = window.localStorage.getItem(SESSION_STORAGE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw);
    return parsed && parsed.access_token ? parsed : null;
  } catch (_) {
    return null;
  }
}

function saveSession(session) {
  state.session = session;
  try {
    if (session) {
      window.localStorage.setItem(SESSION_STORAGE_KEY, JSON.stringify(session));
    } else {
      window.localStorage.removeItem(SESSION_STORAGE_KEY);
    }
  } catch (_) {
    // ignore storage errors
  }
}

async function supabaseAuthFetch(path, method = 'POST', body = undefined, accessToken = null) {
  const { supabaseUrl, supabasePublishableKey } = state.publicConfig;
  if (!supabaseUrl || !supabasePublishableKey) {
    throw new Error('后端尚未配置 SUPABASE_URL 与 SUPABASE_PUBLISHABLE_KEY');
  }
  const headers = {
    apikey: supabasePublishableKey,
    Accept: 'application/json'
  };
  if (accessToken) {
    headers.Authorization = `Bearer ${accessToken}`;
  }
  const options = { method, headers };
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
    options.body = JSON.stringify(body);
  }
  const resp = await fetch(`${supabaseUrl.replace(/\/+$/, '')}${path}`, options);
  const data = await resp.json().catch(() => ({}));
  if (!resp.ok) {
    const msg = data.error_description || data.msg || data.message || data.error || `认证请求失败 (${resp.status})`;
    throw new Error(msg);
  }
  return data;
}

async function ensureFreshAccessToken() {
  if (!state.session || !state.session.access_token) {
    return null;
  }
  const nowSec = Math.floor(Date.now() / 1000);
  const expiresAt = Number(state.session.expires_at || 0);
  if (expiresAt > 0 && expiresAt - nowSec < 90 && state.session.refresh_token) {
    try {
      const refreshed = await supabaseAuthFetch('/auth/v1/token?grant_type=refresh_token', 'POST', {
        refresh_token: state.session.refresh_token
      });
      if (refreshed && refreshed.access_token) {
        saveSession({
          access_token: refreshed.access_token,
          refresh_token: refreshed.refresh_token || state.session.refresh_token,
          expires_at: refreshed.expires_at || nowSec + Number(refreshed.expires_in || 3600),
          user: refreshed.user || state.session.user
        });
      }
    } catch (_) {
      saveSession(null);
      return null;
    }
  }
  return state.session ? state.session.access_token : null;
}

async function signInWithPassword(email, password) {
  const data = await supabaseAuthFetch('/auth/v1/token?grant_type=password', 'POST', { email, password });
  const nowSec = Math.floor(Date.now() / 1000);
  saveSession({
    access_token: data.access_token,
    refresh_token: data.refresh_token,
    expires_at: data.expires_at || nowSec + Number(data.expires_in || 3600),
    user: data.user || { email }
  });
}

async function signUpWithPassword(email, password) {
  const data = await supabaseAuthFetch('/auth/v1/signup', 'POST', { email, password });
  if (data && data.access_token) {
    const nowSec = Math.floor(Date.now() / 1000);
    saveSession({
      access_token: data.access_token,
      refresh_token: data.refresh_token,
      expires_at: data.expires_at || nowSec + Number(data.expires_in || 3600),
      user: data.user || { email }
    });
    return { signedIn: true };
  }
  return { signedIn: false };
}

async function signOut() {
  const token = state.session?.access_token;
  if (token) {
    try {
      await supabaseAuthFetch('/auth/v1/logout', 'POST', undefined, token);
    } catch (_) {
      // ignore network error on logout
    }
  }
  saveSession(null);
  state.userConfig = null;
  state.configured = false;
  state.auditLogs = [];
  state.presets = [];
  renderTopStatus();
  renderAuditLogs();
  renderPresets();
  showToast('已退出登录');
}

/* ============================================================================
 * 后端 REST API 封装（自动附加 Bearer JWT）
 * ============================================================================ */

function isAuthRequired() {
  return Boolean(state.publicConfig.authRequired);
}

function canCallProtectedApis() {
  return Boolean(state.session) || !isAuthRequired();
}

async function backendFetch(path, method = 'GET', body = undefined, requireAuth = false) {
  const headers = { Accept: 'application/json' };
  const token = await ensureFreshAccessToken();
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  } else if (requireAuth && isAuthRequired()) {
    openAuthModal();
    throw new Error('请先登录后再执行该操作');
  }
  const options = { method, headers, cache: 'no-store' };
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
    options.body = JSON.stringify(body);
  }
  const resp = await fetch(path, options);
  const data = await resp.json().catch(() => ({}));
  if (resp.status === 401) {
    saveSession(null);
    renderTopStatus();
    openAuthModal();
    throw new Error(data.error || '登录凭证已过期，请重新登录');
  }
  if (!resp.ok) {
    const err = new Error(data.error || `请求失败 (${resp.status})`);
    err.code = data.code;
    throw err;
  }
  return data;
}

/* ============================================================================
 * 状态同步：Public Config / OBS Health / User Config / Skills / Presets
 * ============================================================================ */

function loadDisabledSkills() {
  try {
    const arr = JSON.parse(window.localStorage.getItem(DISABLED_SKILLS_STORAGE_KEY) || '[]');
    state.disabledSkillIds = new Set(Array.isArray(arr) ? arr : []);
  } catch (_) {
    state.disabledSkillIds = new Set();
  }
}

function persistDisabledSkills() {
  try {
    window.localStorage.setItem(DISABLED_SKILLS_STORAGE_KEY, JSON.stringify([...state.disabledSkillIds]));
  } catch (_) {
    // ignore
  }
}

async function refreshObsHealth() {
  const pill = $('btn-obs-health');
  const label = $('obs-health-text');
  try {
    const data = await backendFetch('/api/ai/health', 'GET');
    if (data.online) {
      pill.classList.add('is-online');
      pill.classList.remove('is-offline');
      const ws = Number(data.connectedClients || 0);
      label.textContent = `OBS 在线 · ${ws}`;
    } else {
      pill.classList.remove('is-online');
      pill.classList.add('is-offline');
      label.textContent = 'OBS 离线';
    }
  } catch (_) {
    pill.classList.remove('is-online');
    pill.classList.add('is-offline');
    label.textContent = 'OBS 离线';
  }
}

async function refreshSkills(rescan = false) {
  try {
    const data = await backendFetch(rescan ? '/api/ai/skills/rescan' : '/api/ai/skills', rescan ? 'POST' : 'GET');
    state.skills = Array.isArray(data.skills) ? data.skills : [];
    state.skillsMeta = data.meta || {};
    renderSkills();
    if (rescan) {
      showToast(`已热重载 ${state.skills.length} 个动态技能`);
    }
  } catch (err) {
    showToast(err.message || '加载 Skills 失败', true);
  }
}

async function refreshUserConfig(autoOpenIfUnconfigured = false) {
  if (!canCallProtectedApis()) {
    renderTopStatus();
    return;
  }
  try {
    const data = await backendFetch('/api/ai/config', 'GET', undefined, true);
    state.userConfig = data.config || null;
    state.configured = Boolean(data.configured);
    state.auditLogs = Array.isArray(data.auditLogs) ? data.auditLogs : [];
    if (data.user && data.user.email && state.session) {
      state.session.user = data.user;
      saveSession(state.session);
    }
    syncSettingsForm();
    renderTopStatus();
    renderAuditLogs();
    if (autoOpenIfUnconfigured && !state.configured) {
      openDrawer('drawer-settings');
      showToast('请先填写您的模型提供商与 API Key');
    }
  } catch (err) {
    showToast(err.message, true);
  }
}

async function refreshPresets() {
  if (!canCallProtectedApis()) {
    state.presets = [];
    renderPresets();
    return;
  }
  try {
    const data = await backendFetch('/api/ai/presets', 'GET', undefined, true);
    state.presets = Array.isArray(data.presets) ? data.presets : [];
    renderPresets();
  } catch (err) {
    showToast(err.message || '读取预设失败', true);
  }
}

/* ============================================================================
 * UI 渲染：顶部栏、模型设置、Skills、预设、审计日志
 * ============================================================================ */

function renderTopStatus() {
  const modelBadge = $('btn-model-badge');
  const authChip = $('btn-auth-chip');
  const settingsEmail = $('settings-email');
  const logoutBtn = $('btn-logout');
  const banner = $('setup-banner');
  const bannerText = $('setup-banner-text');
  const bannerBtn = $('btn-setup-banner-action');

  if (state.session) {
    const email = state.session.user?.email || '已登录';
    const shortEmail = email.includes('@') ? email.split('@')[0] : email;
    authChip.textContent = shortEmail.slice(0, 10);
    authChip.title = `当前账号：${email}（点击查看设置）`;
    settingsEmail.textContent = `当前账号：${email}`;
    logoutBtn.classList.remove('is-hidden');
  } else if (!isAuthRequired()) {
    authChip.textContent = '免登录';
    authChip.title = '当前为本地免登录模式（点击可选登录 Supabase 云端同步）';
    settingsEmail.textContent = '本地免登录模式（API Key 已加密存于本机 data/）';
    logoutBtn.classList.add('is-hidden');
  } else {
    authChip.textContent = '登录';
    authChip.title = '登录或注册 Supabase 账号';
    settingsEmail.textContent = '未登录（请先登录以加密保存配置）';
    logoutBtn.classList.add('is-hidden');
  }

  if (state.configured && state.userConfig) {
    modelBadge.textContent = `${state.userConfig.provider} / ${state.userConfig.modelId}`;
    modelBadge.title = `点击切换模型（当前：${state.userConfig.provider} · ${state.userConfig.modelId}）`;
  } else {
    modelBadge.textContent = '未配置模型';
    modelBadge.title = '点击配置个人模型与 API Key';
  }

  if (!state.session && isAuthRequired()) {
    banner.classList.remove('is-hidden');
    bannerText.textContent = '请先登录 Supabase 账号以启用个人模型配置与云端预设。';
    bannerBtn.textContent = '登录 / 注册';
    bannerBtn.onclick = () => openAuthModal();
  } else if (!state.configured) {
    banner.classList.remove('is-hidden');
    bannerText.textContent = '尚未配置可用大模型，请填写 Provider / Model ID / API Key。';
    bannerBtn.textContent = '去配置模型';
    bannerBtn.onclick = () => openDrawer('drawer-settings');
  } else {
    banner.classList.add('is-hidden');
  }
}

function syncSettingsForm() {
  const cfg = state.userConfig || {};
  $('cfg-provider').value = cfg.provider || 'openai';
  $('cfg-model-id').value = cfg.modelId || 'gpt-4o-mini';
  $('cfg-base-url').value = cfg.baseUrl || '';
  $('cfg-api-key').value = '';
  $('cfg-obs-url').value = cfg.obsBackendUrl || state.publicConfig.defaultObsBackendUrl || 'http://localhost:8080';
  $('cfg-auto-approve').checked = cfg.autoApproveLowRisk !== false;
  $('cfg-custom-prompt').value = cfg.customSystemPrompt || '';
  $('cfg-key-hint').textContent = cfg.hasApiKey && cfg.apiKeyHint ? `已保存: ${cfg.apiKeyHint}` : '';
  updateBaseUrlHint();
}

function updateBaseUrlHint() {
  const provider = $('cfg-provider').value;
  const hint = $('cfg-baseurl-hint');
  if (provider === 'openai-compatible') {
    hint.textContent = '（必填，如 DeepSeek / 硅基流动 / 本地 Ollama）';
  } else {
    hint.textContent = '（可选，留空走官方默认接口）';
  }
}

function renderSkills() {
  const container = $('skills-list');
  const countEl = $('skills-count-badge');
  const dirEl = $('skills-dir-meta');

  const activeCount = state.skills.filter((s) => !state.disabledSkillIds.has(s.id)).length;
  countEl.textContent = String(activeCount);
  dirEl.textContent = state.skillsMeta?.skillsDir || 'skills/';

  if (!state.skills.length) {
    container.innerHTML = '<div class="empty-hint">未扫描到技能，请检查 skills/*/SKILL.md 后点击重新扫描。</div>';
    return;
  }

  container.innerHTML = state.skills.map((skill) => {
    const enabled = !state.disabledSkillIds.has(skill.id);
    const triggers = (skill.triggers || []).slice(0, 6).map((t) => `<span class="tag">${escapeHtml(t)}</span>`).join('');
    const tools = (skill.recommendedTools || []).map((t) => `<span class="tag tag--tool">${escapeHtml(t)}</span>`).join('');
    return `
      <div class="item-card">
        <div class="item-card__head">
          <span class="item-card__title">${escapeHtml(skill.name || skill.id)}</span>
          <input class="switch skill-toggle" type="checkbox" data-skill-id="${escapeHtml(skill.id)}" ${enabled ? 'checked' : ''} aria-label="切换技能">
        </div>
        <div class="item-card__desc">${escapeHtml(skill.description || '无说明')}</div>
        ${triggers ? `<div class="tag-list">${triggers}</div>` : ''}
        ${tools ? `<div class="tag-list">${tools}</div>` : ''}
      </div>
    `;
  }).join('');

  container.querySelectorAll('.skill-toggle').forEach((chk) => {
    chk.addEventListener('change', () => {
      const id = chk.dataset.skillId;
      if (chk.checked) {
        state.disabledSkillIds.delete(id);
      } else {
        state.disabledSkillIds.add(id);
      }
      persistDisabledSkills();
      renderSkills();
    });
  });
}

function renderPresets() {
  const container = $('presets-list');
  if (!canCallProtectedApis()) {
    container.innerHTML = '<div class="empty-hint">请先登录后查看与保存云端预设。</div>';
    return;
  }
  if (!state.presets.length) {
    container.innerHTML = '<div class="empty-hint">还没有保存过场景预设，点击上方按钮采集当前 OBS 配置。</div>';
    return;
  }

  container.innerHTML = state.presets.map((p) => {
    const time = p.updated_at ? new Date(p.updated_at).toLocaleString('zh-CN', { hour12: false }) : '';
    return `
      <div class="item-card">
        <div class="item-card__head">
          <span class="item-card__title">${escapeHtml(p.preset_name)}</span>
          <span class="muted mono-xs">${escapeHtml(time)}</span>
        </div>
        ${p.description ? `<div class="item-card__desc">${escapeHtml(p.description)}</div>` : ''}
        <div class="btn-row btn-row--2 mt-6">
          <button class="btn btn--primary btn--xs preset-apply-btn" data-preset-id="${escapeHtml(p.id)}" data-preset-name="${escapeHtml(p.preset_name)}" type="button">⚡ 一键应用</button>
          <button class="btn btn--ghost btn--xs preset-del-btn" data-preset-id="${escapeHtml(p.id)}" type="button">删除</button>
        </div>
      </div>
    `;
  }).join('');

  container.querySelectorAll('.preset-apply-btn').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const id = btn.dataset.presetId;
      const name = btn.dataset.presetName;
      if (!window.confirm(`确认应用云端预设「${name}」？这会覆盖当前 OBS 多模块配置。`)) {
        return;
      }
      btn.disabled = true;
      try {
        const res = await backendFetch('/api/ai/presets/apply', 'POST', { presetId: id }, true);
        showToast(`已应用预设「${name}」（生效：${(res.appliedSections || []).join(', ')}）`);
        refreshObsHealth();
        refreshUserConfig(false);
      } catch (err) {
        showToast(err.message, true);
      } finally {
        btn.disabled = false;
      }
    });
  });

  container.querySelectorAll('.preset-del-btn').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const id = btn.dataset.presetId;
      if (!window.confirm('确认删除这条云端预设？')) return;
      btn.disabled = true;
      try {
        await backendFetch(`/api/ai/presets?id=${encodeURIComponent(id)}`, 'DELETE', undefined, true);
        showToast('已删除云端预设');
        await refreshPresets();
      } catch (err) {
        showToast(err.message, true);
        btn.disabled = false;
      }
    });
  });
}

function renderAuditLogs() {
  const container = $('audit-log-list');
  if (!state.auditLogs.length) {
    container.innerHTML = '<div class="empty-hint">暂无审计记录</div>';
    return;
  }
  container.innerHTML = state.auditLogs.map((log) => {
    const risk = String(log.risk_level || 'low').toLowerCase();
    const decision = String(log.decision || 'auto');
    const ts = log.created_at ? new Date(log.created_at).toLocaleTimeString('zh-CN', { hour12: false }) : '';
    return `
      <div class="audit-item">
        <div class="audit-item__head">
          <span class="audit-item__tool">${escapeHtml(log.tool_name || '')}</span>
          <span>
            <span class="risk-tag risk-tag--${risk === 'high' ? 'high' : 'low'}">${escapeHtml(risk)}</span>
            <span class="tag">${escapeHtml(decision)}</span>
          </span>
        </div>
        <div class="muted">${escapeHtml(log.result_summary || '')}</div>
        <div class="muted mono-xs">${escapeHtml(ts)}</div>
      </div>
    `;
  }).join('');
}

/* ============================================================================
 * 抽屉与弹窗控制
 * ============================================================================ */

function closeAllDrawers() {
  document.querySelectorAll('.drawer').forEach((d) => d.classList.add('is-hidden'));
  $('drawer-backdrop').classList.add('is-hidden');
}

function openDrawer(drawerId) {
  closeAllDrawers();
  const el = $(drawerId);
  if (!el) return;
  el.classList.remove('is-hidden');
  $('drawer-backdrop').classList.remove('is-hidden');
}

function openAuthModal() {
  const modal = $('auth-modal');
  const warn = $('auth-supabase-warning');
  if (!state.publicConfig.supabaseConfigured) {
    warn.textContent = '服务端尚未检测到 SUPABASE_URL 或 SUPABASE_PUBLISHABLE_KEY，请在 .env.local 或 application.yml 中配置后重启。';
    warn.classList.remove('is-hidden');
  } else {
    warn.classList.add('is-hidden');
  }
  $('auth-feedback').classList.add('is-hidden');
  modal.classList.remove('is-hidden');
}

function closeAuthModal() {
  $('auth-modal').classList.add('is-hidden');
}

/* ============================================================================
 * 流式对话与 SSE 解析（text-delta / tool-start / tool-result / approval-required / done）
 * ============================================================================ */

function scrollToBottom() {
  const box = $('chat-messages');
  box.scrollTop = box.scrollHeight;
}

function hideWelcome() {
  const welcome = $('chat-welcome');
  if (welcome) welcome.classList.add('is-hidden');
}

function appendUserMessage(text) {
  hideWelcome();
  const row = document.createElement('div');
  row.className = 'msg-row msg-row--user';
  const bubble = document.createElement('div');
  bubble.className = 'msg-bubble';
  bubble.textContent = text;
  row.appendChild(bubble);
  $('chat-messages').appendChild(row);
  scrollToBottom();
}

function createAssistantTurnView() {
  hideWelcome();
  const row = document.createElement('div');
  row.className = 'msg-row msg-row--assistant';

  const toolsContainer = document.createElement('div');
  toolsContainer.className = 'card-stack';
  toolsContainer.style.width = '100%';

  const bubble = document.createElement('div');
  bubble.className = 'msg-bubble typing-cursor';
  bubble.innerHTML = '<span class="muted">思考中...</span>';

  row.appendChild(toolsContainer);
  row.appendChild(bubble);
  $('chat-messages').appendChild(row);
  scrollToBottom();

  return { row, toolsContainer, bubble, textBuffer: '', toolCards: new Map() };
}

function renderToolStartCard(turnView, payload) {
  const details = document.createElement('details');
  details.className = 'tool-card tool-card--running';
  const risk = String(payload.riskLevel || 'low').toLowerCase();
  const safeArgs = JSON.stringify(payload.auditArgs || {}, null, 2);

  details.innerHTML = `
    <summary>
      <span class="tool-card__status">⏳</span>
      <span class="tool-card__name">${escapeHtml(payload.toolName)}</span>
      <span class="risk-tag risk-tag--${risk === 'high' ? 'high' : 'low'}">${escapeHtml(risk)}</span>
    </summary>
    <div class="tool-card__body">
      <div class="tool-card__summary">正在执行：${escapeHtml(payload.argsSummary || '无参数')}</div>
      <pre class="tool-card__pre">${escapeHtml(safeArgs)}</pre>
    </div>
  `;
  turnView.toolsContainer.appendChild(details);
  turnView.toolCards.set(payload.toolCallId, details);
  scrollToBottom();
}

function updateToolResultCard(turnView, payload) {
  let details = turnView.toolCards.get(payload.toolCallId);
  if (!details) {
    renderToolStartCard(turnView, payload);
    details = turnView.toolCards.get(payload.toolCallId);
  }
  const ok = Boolean(payload.ok);
  details.classList.remove('tool-card--running');
  details.classList.add(ok ? 'tool-card--ok' : 'tool-card--err');
  const statusEl = details.querySelector('.tool-card__status');
  if (statusEl) statusEl.textContent = ok ? '✓' : '✕';
  const summaryEl = details.querySelector('.tool-card__summary');
  if (summaryEl) summaryEl.textContent = payload.summary || (ok ? '执行完成' : '执行失败');
  scrollToBottom();
}

function renderApprovalCard(turnView, approval) {
  const card = document.createElement('div');
  card.className = 'approval-card';
  const prettyArgs = JSON.stringify(approval.toolArgs || {}, null, 2);

  card.innerHTML = `
    <div class="approval-card__head">
      <span class="approval-card__title">⚠ 高风险操作审批确认</span>
      <span class="risk-tag risk-tag--high">${escapeHtml(approval.riskLevel || 'high')}</span>
    </div>
    <div class="approval-card__impact">${escapeHtml(approval.impactSummary || '')}</div>
    <div class="approval-card__meta">工具：${escapeHtml(approval.toolName)} · ${escapeHtml(approval.argsSummary || '')}</div>
    <pre class="tool-card__pre">${escapeHtml(prettyArgs)}</pre>
    <input class="input approval-note-input" type="text" placeholder="可选审批备注（例如：本局已结束，允许清零）">
    <div class="approval-card__actions">
      <button class="btn btn--success btn-approve-yes" type="button">✓ 批准执行</button>
      <button class="btn btn--danger btn-approve-no" type="button">✕ 拒绝</button>
    </div>
    <div class="approval-card__state is-hidden"></div>
  `;

  const yesBtn = card.querySelector('.btn-approve-yes');
  const noBtn = card.querySelector('.btn-approve-no');
  const noteInput = card.querySelector('.approval-note-input');
  const stateLabel = card.querySelector('.approval-card__state');

  const submitDecision = async (approved) => {
    yesBtn.disabled = true;
    noBtn.disabled = true;
    noteInput.disabled = true;
    stateLabel.classList.remove('is-hidden');
    stateLabel.textContent = approved ? '正在执行高风险操作...' : '正在中止操作...';

    try {
      const res = await backendFetch('/api/ai/chat/approve', 'POST', {
        threadId: approval.threadId,
        approved,
        note: noteInput.value.trim()
      }, true);

      card.classList.add(approved ? 'is-resolved-approved' : 'is-resolved-rejected');
      card.querySelector('.approval-card__actions').classList.add('is-hidden');
      noteInput.classList.add('is-hidden');
      stateLabel.textContent = approved
        ? (res.ok ? `✓ 已批准并执行：${res.resultSummary || '完成'}` : `⚠ 执行异常：${res.errorMessage || res.resultSummary}`)
        : `✕ 已拒绝：${res.resultSummary || '操作已取消'}`;

      if (res.agentSummary) {
        const followRow = document.createElement('div');
        followRow.className = 'msg-row msg-row--assistant';
        const followBubble = document.createElement('div');
        followBubble.className = 'msg-bubble';
        followBubble.innerHTML = renderSimpleMarkdown(res.agentSummary);
        followRow.appendChild(followBubble);
        $('chat-messages').appendChild(followRow);
        state.chatHistory.push({ role: 'assistant', content: res.agentSummary });
        scrollToBottom();
      }
      refreshObsHealth();
      refreshUserConfig(false);
    } catch (err) {
      yesBtn.disabled = false;
      noBtn.disabled = false;
      noteInput.disabled = false;
      stateLabel.textContent = `处理失败：${err.message}`;
      showToast(err.message, true);
    }
  };

  yesBtn.addEventListener('click', () => submitDecision(true));
  noBtn.addEventListener('click', () => submitDecision(false));

  turnView.toolsContainer.appendChild(card);
  scrollToBottom();
}

function setStreamingUI(active) {
  state.streaming = active;
  $('btn-send').classList.toggle('is-hidden', active);
  $('btn-stop').classList.toggle('is-hidden', !active);
  $('chat-input').disabled = active;
}

async function sendChatMessage(rawText) {
  const text = String(rawText || '').trim();
  if (!text || state.streaming) return;

  const token = await ensureFreshAccessToken();
  if (!token && isAuthRequired()) {
    openAuthModal();
    showToast('请先登录 Supabase 账号', true);
    return;
  }
  if (!state.configured) {
    openDrawer('drawer-settings');
    showToast('请先保存模型配置后再对话', true);
    return;
  }

  appendUserMessage(text);
  state.chatHistory.push({ role: 'user', content: text });
  const turnView = createAssistantTurnView();

  const abortController = new AbortController();
  state.abortController = abortController;
  setStreamingUI(true);

  try {
    const chatHeaders = {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream, application/json'
    };
    if (token) {
      chatHeaders.Authorization = `Bearer ${token}`;
    }
    const resp = await fetch('/api/ai/chat', {
      method: 'POST',
      headers: chatHeaders,
      body: JSON.stringify({
        threadId: state.threadId,
        messages: state.chatHistory.slice(-16),
        disabledSkillIds: [...state.disabledSkillIds]
      }),
      signal: abortController.signal
    });

    if (!resp.ok) {
      const errData = await resp.json().catch(() => ({}));
      if (resp.status === 401) {
        saveSession(null);
        renderTopStatus();
        openAuthModal();
      } else if (errData.code === 'AI_CONFIG_REQUIRED') {
        openDrawer('drawer-settings');
      }
      throw new Error(errData.error || `请求失败 (${resp.status})`);
    }

    const reader = resp.body.getReader();
    const decoder = new TextDecoder('utf-8');
    let sseBuffer = '';

    const handleSseBlock = (block) => {
      const lines = block.split('\n');
      let eventName = 'message';
      const dataLines = [];
      for (const line of lines) {
        if (line.startsWith('event:')) {
          eventName = line.slice(6).trim();
        } else if (line.startsWith('data:')) {
          dataLines.push(line.slice(5).trim());
        }
      }
      if (!dataLines.length) return;
      let payload;
      try {
        payload = JSON.parse(dataLines.join('\n'));
      } catch (_) {
        payload = { delta: dataLines.join('\n') };
      }

      switch (eventName) {
        case 'text-delta':
          turnView.textBuffer += payload.delta || '';
          turnView.bubble.innerHTML = renderSimpleMarkdown(turnView.textBuffer);
          scrollToBottom();
          break;
        case 'tool-start':
          renderToolStartCard(turnView, payload);
          break;
        case 'tool-result':
          updateToolResultCard(turnView, payload);
          break;
        case 'approval-required':
          renderApprovalCard(turnView, payload);
          break;
        case 'error':
          turnView.bubble.classList.add('msg-error');
          turnView.textBuffer = payload.message || '执行发生异常';
          turnView.bubble.innerHTML = renderSimpleMarkdown(turnView.textBuffer);
          break;
        case 'done':
          if (payload.threadId) {
            state.threadId = payload.threadId;
          }
          break;
        default:
          break;
      }
    };

    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      sseBuffer += decoder.decode(value, { stream: true }).replace(/\r\n/g, '\n');
      let splitIdx;
      while ((splitIdx = sseBuffer.indexOf('\n\n')) !== -1) {
        const block = sseBuffer.slice(0, splitIdx).trim();
        sseBuffer = sseBuffer.slice(splitIdx + 2);
        if (block) {
          handleSseBlock(block);
        }
      }
    }
    if (sseBuffer.trim()) {
      handleSseBlock(sseBuffer.trim());
    }

    turnView.bubble.classList.remove('typing-cursor');
    if (turnView.textBuffer.trim()) {
      state.chatHistory.push({ role: 'assistant', content: turnView.textBuffer });
    } else if (turnView.toolCards.size > 0) {
      turnView.bubble.innerHTML = '<span class="muted">工具执行完成。</span>';
    }
    refreshObsHealth();
  } catch (err) {
    turnView.bubble.classList.remove('typing-cursor');
    if (err.name === 'AbortError') {
      turnView.bubble.innerHTML = renderSimpleMarkdown((turnView.textBuffer || '') + '\n（已手动停止生成）');
    } else {
      turnView.bubble.classList.add('msg-error');
      turnView.bubble.textContent = err.message || '对话流中断';
      showToast(err.message || '对话失败', true);
    }
  } finally {
    state.abortController = null;
    setStreamingUI(false);
    $('chat-input').focus();
  }
}

/* ============================================================================
 * 事件绑定与初始化
 * ============================================================================ */

function bindEvents() {
  // 抽屉开关
  $('btn-open-settings').addEventListener('click', () => {
    openDrawer('drawer-settings');
    if (canCallProtectedApis()) refreshUserConfig(false);
  });
  $('btn-model-badge').addEventListener('click', () => {
    openDrawer('drawer-settings');
    if (canCallProtectedApis()) refreshUserConfig(false);
  });
  $('btn-open-skills').addEventListener('click', () => {
    openDrawer('drawer-skills');
    refreshSkills(false);
  });
  $('btn-open-presets').addEventListener('click', () => {
    openDrawer('drawer-presets');
    refreshPresets();
  });
  $('btn-auth-chip').addEventListener('click', () => {
    if (state.session) {
      openDrawer('drawer-settings');
    } else {
      openAuthModal();
    }
  });

  document.querySelectorAll('[data-close-drawer]').forEach((btn) => {
    btn.addEventListener('click', closeAllDrawers);
  });
  $('drawer-backdrop').addEventListener('click', closeAllDrawers);
  $('btn-close-auth').addEventListener('click', closeAuthModal);

  // 新建对话
  $('btn-new-chat').addEventListener('click', () => {
    if (state.streaming && state.abortController) {
      state.abortController.abort();
    }
    state.chatHistory = [];
    state.threadId = generateThreadId();
    const box = $('chat-messages');
    box.querySelectorAll('.msg-row').forEach((n) => n.remove());
    $('chat-welcome')?.classList.remove('is-hidden');
    showToast('已开启新对话');
  });

  $('btn-obs-health').addEventListener('click', async () => {
    await refreshObsHealth();
    showToast('已刷新 OBS 状态');
  });

  // 快捷指令胶囊
  document.querySelectorAll('.quick-chip').forEach((chip) => {
    chip.addEventListener('click', () => {
      const prompt = chip.dataset.prompt;
      if (prompt) sendChatMessage(prompt);
    });
  });

  // 聊天输入框提交与快捷键
  const input = $('chat-input');
  input.addEventListener('input', () => {
    input.style.height = 'auto';
    input.style.height = Math.min(110, input.scrollHeight) + 'px';
  });
  input.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      const val = input.value;
      input.value = '';
      input.style.height = 'auto';
      sendChatMessage(val);
    }
  });
  $('chat-form').addEventListener('submit', (e) => {
    e.preventDefault();
    const val = input.value;
    input.value = '';
    input.style.height = 'auto';
    sendChatMessage(val);
  });
  $('btn-stop').addEventListener('click', () => {
    if (state.abortController) state.abortController.abort();
  });

  // 供应商模板快捷填充
  document.querySelectorAll('.tpl-chip').forEach((btn) => {
    btn.addEventListener('click', () => {
      const tpl = PROVIDER_TEMPLATES[btn.dataset.tpl];
      if (!tpl) return;
      $('cfg-provider').value = tpl.provider;
      $('cfg-model-id').value = tpl.modelId;
      $('cfg-base-url').value = tpl.baseUrl;
      updateBaseUrlHint();
      showToast(`已填充 ${btn.textContent} 模板，请输入 API Key 后保存`);
    });
  });
  $('cfg-provider').addEventListener('change', updateBaseUrlHint);

  // 测试模型连通性
  $('btn-test-conn').addEventListener('click', async () => {
    const btn = $('btn-test-conn');
    const resultEl = $('cfg-test-result');
    btn.disabled = true;
    resultEl.className = 'probe-result';
    resultEl.textContent = '正在发送 Ping 探测（超时 15 秒）...';
    try {
      const res = await backendFetch('/api/ai/config/test', 'POST', {
        provider: $('cfg-provider').value,
        modelId: $('cfg-model-id').value.trim(),
        baseUrl: $('cfg-base-url').value.trim(),
        apiKey: $('cfg-api-key').value.trim()
      }, true);

      if (res.ok) {
        resultEl.className = 'probe-result probe-result--ok';
        resultEl.textContent = `✓ 连接成功（${res.latencyMs} ms）· ${res.provider}/${res.model} · 回复：${res.replyPreview || 'OK'}`;
      } else {
        resultEl.className = 'probe-result probe-result--err';
        resultEl.textContent = `✕ 连接失败（${res.latencyMs} ms）：${res.error || '请检查模型与 API Key'}`;
      }
    } catch (err) {
      resultEl.className = 'probe-result probe-result--err';
      resultEl.textContent = `✕ 探测异常：${err.message}`;
    } finally {
      btn.disabled = false;
    }
  });

  // 保存模型配置
  $('btn-save-config').addEventListener('click', async () => {
    const btn = $('btn-save-config');
    btn.disabled = true;
    try {
      const payload = {
        provider: $('cfg-provider').value,
        modelId: $('cfg-model-id').value.trim(),
        baseUrl: $('cfg-base-url').value.trim(),
        obsBackendUrl: $('cfg-obs-url').value.trim(),
        autoApproveLowRisk: $('cfg-auto-approve').checked,
        customSystemPrompt: $('cfg-custom-prompt').value.trim()
      };
      const rawKey = $('cfg-api-key').value.trim();
      if (rawKey) {
        payload.apiKey = rawKey;
      }
      const res = await backendFetch('/api/ai/config', 'PUT', payload, true);
      state.userConfig = res.config;
      state.configured = Boolean(res.configured);
      state.auditLogs = Array.isArray(res.auditLogs) ? res.auditLogs : state.auditLogs;
      syncSettingsForm();
      renderTopStatus();
      renderAuditLogs();
      showToast(res.encryptionWarning ? '已保存（提示：建议配置 CONFIG_ENCRYPTION_SECRET）' : '模型配置已加密保存并即时生效');
      if (state.configured) {
        closeAllDrawers();
      }
    } catch (err) {
      showToast(err.message, true);
    } finally {
      btn.disabled = false;
    }
  });

  $('btn-refresh-audit').addEventListener('click', () => refreshUserConfig(false));
  $('btn-logout').addEventListener('click', signOut);

  // Skills 热重载
  $('btn-rescan-skills').addEventListener('click', () => refreshSkills(true));

  // 云端预设保存与刷新
  $('btn-save-preset').addEventListener('click', async () => {
    const name = $('preset-name-input').value.trim();
    const description = $('preset-desc-input').value.trim();
    if (!name) {
      showToast('请输入预设名称', true);
      return;
    }
    const btn = $('btn-save-preset');
    btn.disabled = true;
    try {
      await backendFetch('/api/ai/presets', 'POST', { presetName: name, description }, true);
      $('preset-name-input').value = '';
      $('preset-desc-input').value = '';
      showToast(`已保存脱敏云端预设「${name}」`);
      await refreshPresets();
    } catch (err) {
      showToast(err.message, true);
    } finally {
      btn.disabled = false;
    }
  });
  $('btn-refresh-presets').addEventListener('click', refreshPresets);

  // Supabase 登录 / 注册切换与提交
  document.querySelectorAll('.auth-tab').forEach((tab) => {
    tab.addEventListener('click', () => {
      state.authMode = tab.dataset.authMode;
      document.querySelectorAll('.auth-tab').forEach((t) => t.classList.toggle('is-active', t === tab));
      $('btn-auth-submit').textContent = state.authMode === 'signup' ? '注册账号' : '登录';
      $('auth-feedback').classList.add('is-hidden');
    });
  });

  $('auth-form').addEventListener('submit', async (e) => {
    e.preventDefault();
    const email = $('auth-email').value.trim();
    const password = $('auth-password').value;
    const submitBtn = $('btn-auth-submit');
    const feedback = $('auth-feedback');

    submitBtn.disabled = true;
    feedback.classList.add('is-hidden');
    try {
      if (state.authMode === 'signup') {
        const res = await signUpWithPassword(email, password);
        if (res.signedIn) {
          closeAuthModal();
          showToast('注册并登录成功');
          await refreshUserConfig(true);
          await refreshPresets();
        } else {
          feedback.className = 'alert alert--ok mt-8';
          feedback.textContent = '注册成功！请前往邮箱点击验证链接后再返回登录。';
          feedback.classList.remove('is-hidden');
        }
      } else {
        await signInWithPassword(email, password);
        closeAuthModal();
        showToast('登录成功');
        await refreshUserConfig(true);
        await refreshPresets();
      }
    } catch (err) {
      feedback.className = 'alert alert--err mt-8';
      feedback.textContent = err.message || '认证失败';
      feedback.classList.remove('is-hidden');
    } finally {
      submitBtn.disabled = false;
    }
  });
}

async function init() {
  loadDisabledSkills();
  state.session = loadSavedSession();
  bindEvents();

  try {
    state.publicConfig = await backendFetch('/api/ai/public-config', 'GET');
  } catch (err) {
    showToast('无法加载前端初始化配置：' + err.message, true);
  }

  renderTopStatus();
  await Promise.all([
    refreshObsHealth(),
    refreshSkills(false)
  ]);

  if (canCallProtectedApis()) {
    await refreshUserConfig(false);
    await refreshPresets();
  }

  // 每 15 秒静默刷新一次 OBS 连接健康状态
  window.setInterval(refreshObsHealth, 15000);
}

document.addEventListener('DOMContentLoaded', init);
