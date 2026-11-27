'use client';

import { useChat } from '@ai-sdk/react';
import { DefaultChatTransport, type DynamicToolUIPart, type UIMessage } from 'ai';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { getSupabaseBrowserClient } from '@/lib/supabase-browser';
import type {
  PendingApprovalPayload,
  SkillDefinition,
  UserAiConfigPublic,
  UserObsPresetRecord,
} from '@/lib/types';
import { AuthModal } from './AuthModal';
import { PresetsDrawer } from './PresetsDrawer';
import { SettingsDrawer } from './SettingsDrawer';
import { SkillsDrawer } from './SkillsDrawer';

type ObsAssistantUIMessage = UIMessage<
  unknown,
  {
    approval: PendingApprovalPayload;
  }
>;

interface ObsHealthState {
  online: boolean;
  obsBackendUrl: string;
  connectedClients: number;
  overlayStyle?: string;
  latencyMs?: number;
  error?: string;
}

interface ApprovalResolutionState {
  status: 'submitting' | 'approved' | 'rejected' | 'error';
  message?: string;
}

const DEFAULT_CONFIG: UserAiConfigPublic = {
  provider: 'openai',
  baseUrl: '',
  modelId: 'gpt-4o-mini',
  hasApiKey: false,
  apiKeyHint: '',
  obsBackendUrl: 'http://localhost:8080',
  autoApproveLowRisk: true,
  customSystemPrompt: '',
};

const QUICK_CHIPS = [
  { label: '切到极简模式', prompt: '把 OBS 画面切到极简模式，弹幕也改成极简文字主题' },
  {
    label: 'OneShot PK + 5分倒计时',
    prompt: '开启 OneShot PK 并设 5 分钟倒计时且开始计时',
  },
  {
    label: '保存当前配置到云端',
    prompt: '请抓取当前 OBS 配置并保存为云端预设「默认直播预设」',
  },
  {
    label: '开启防刷屏模式',
    prompt: '直播间开启防刷屏模式，3 秒内最多发 2 条，并开启 3 级粉丝牌门槛',
  },
  {
    label: '重置 PK 比分(高风险)',
    prompt: '请重置当前 PK 比分并恢复平局状态',
  },
];

function formatJsonPreview(value: unknown): string {
  try {
    return JSON.stringify(value, null, 2);
  } catch {
    return String(value);
  }
}

export function ObsAssistantApp() {
  const [userEmail, setUserEmail] = useState<string | null>(null);
  const [accessToken, setAccessToken] = useState<string | null>(null);
  const [authReady, setAuthReady] = useState(false);

  const [aiConfig, setAiConfig] = useState<UserAiConfigPublic>(DEFAULT_CONFIG);
  const [aiConfigured, setAiConfigured] = useState(false);

  const [skills, setSkills] = useState<SkillDefinition[]>([]);
  const [disabledSkillIds, setDisabledSkillIds] = useState<string[]>([]);
  const [skillsLastScannedAt, setSkillsLastScannedAt] = useState<string | null>(null);
  const [rescanningSkills, setRescanningSkills] = useState(false);

  const [presets, setPresets] = useState<UserObsPresetRecord[]>([]);
  const [loadingPresets, setLoadingPresets] = useState(false);

  const [obsHealth, setObsHealth] = useState<ObsHealthState>({
    online: false,
    obsBackendUrl: 'http://localhost:8080',
    connectedClients: 0,
  });

  const [authModalOpen, setAuthModalOpen] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [skillsOpen, setSkillsOpen] = useState(false);
  const [presetsOpen, setPresetsOpen] = useState(false);

  const [inputText, setInputText] = useState('');
  const [toast, setToast] = useState<string | null>(null);
  const [approvalStates, setApprovalStates] = useState<
    Record<string, ApprovalResolutionState>
  >({});

  const autoOpenedSettingsRef = useRef(false);
  const accessTokenRef = useRef<string | null>(null);
  const enabledSkillIdsRef = useRef<string[]>([]);
  const feedEndRef = useRef<HTMLDivElement | null>(null);

  const showToast = useCallback((msg: string) => {
    setToast(msg);
  }, []);

  useEffect(() => {
    if (!toast) return;
    const id = setTimeout(() => setToast(null), 3200);
    return () => clearTimeout(id);
  }, [toast]);

  useEffect(() => {
    accessTokenRef.current = accessToken;
  }, [accessToken]);

  const enabledSkillIds = useMemo(() => {
    const disabled = new Set(disabledSkillIds);
    return skills.filter((s) => !disabled.has(s.id)).map((s) => s.id);
  }, [skills, disabledSkillIds]);

  useEffect(() => {
    enabledSkillIdsRef.current = enabledSkillIds;
  }, [enabledSkillIds]);

  const transport = useMemo(
    () =>
      new DefaultChatTransport<ObsAssistantUIMessage>({
        api: '/api/chat',
        headers: (): Record<string, string> => {
          const token = accessTokenRef.current;
          return token ? { Authorization: `Bearer ${token}` } : {};
        },
        body: () => ({
          enabledSkillIds: enabledSkillIdsRef.current,
        }),
      }),
    []
  );

  const { messages, setMessages, sendMessage, status, error, stop, clearError } =
    useChat<ObsAssistantUIMessage>({
      transport,
      onError: (err) => {
        if (
          err.message.includes('AI_CONFIG_REQUIRED') ||
          err.message.includes('API Key')
        ) {
          setSettingsOpen(true);
        }
      },
      onFinish: () => {
        void checkObsHealth();
      },
    });

  const isBusy = status === 'submitted' || status === 'streaming';

  useEffect(() => {
    feedEndRef.current?.scrollIntoView({ behavior: 'smooth', block: 'end' });
  }, [messages, approvalStates]);

  const checkObsHealth = useCallback(async (overrideUrl?: string) => {
    try {
      const params = overrideUrl
        ? `?obsUrl=${encodeURIComponent(overrideUrl)}`
        : '';
      const token = accessTokenRef.current;
      const res = await fetch(`/api/obs/health${params}`, {
        headers: token ? { Authorization: `Bearer ${token}` } : undefined,
      });
      const data = (await res.json()) as ObsHealthState;
      setObsHealth(data);
    } catch {
      setObsHealth((prev) => ({ ...prev, online: false }));
    }
  }, []);

  const loadSkills = useCallback(async () => {
    try {
      const res = await fetch('/api/skills');
      if (!res.ok) return;
      const data = await res.json();
      setSkills(Array.isArray(data.skills) ? data.skills : []);
      setSkillsLastScannedAt(data.meta?.lastScannedAt ?? null);
    } catch {
      // ignore transient error
    }
  }, []);

  const handleRescanSkills = useCallback(async () => {
    setRescanningSkills(true);
    try {
      const res = await fetch('/api/skills/rescan', { method: 'POST' });
      const data = await res.json();
      if (res.ok) {
        setSkills(Array.isArray(data.skills) ? data.skills : []);
        setSkillsLastScannedAt(data.meta?.lastScannedAt ?? null);
        showToast(`已热扫描 ${data.skills?.length ?? 0} 个 Skills`);
      }
    } finally {
      setRescanningSkills(false);
    }
  }, [showToast]);

  const loadUserConfig = useCallback(
    async (token: string, allowAutoPromptSettings: boolean) => {
      try {
        const res = await fetch('/api/config', {
          headers: { Authorization: `Bearer ${token}` },
        });
        if (!res.ok) return;
        const data = await res.json();
        const cfg = (data.config || DEFAULT_CONFIG) as UserAiConfigPublic;
        setAiConfig(cfg);
        setAiConfigured(Boolean(data.configured));
        void checkObsHealth(cfg.obsBackendUrl);

        if (
          allowAutoPromptSettings &&
          !data.configured &&
          !autoOpenedSettingsRef.current
        ) {
          autoOpenedSettingsRef.current = true;
          setSettingsOpen(true);
        }
      } catch {
        // ignore network hiccup
      }
    },
    [checkObsHealth]
  );

  const loadPresets = useCallback(async (tokenOverride?: string | null) => {
    const token = tokenOverride ?? accessTokenRef.current;
    if (!token) {
      setPresets([]);
      return;
    }
    setLoadingPresets(true);
    try {
      const res = await fetch('/api/presets', {
        headers: { Authorization: `Bearer ${token}` },
      });
      if (!res.ok) return;
      const data = await res.json();
      setPresets(Array.isArray(data.presets) ? data.presets : []);
    } finally {
      setLoadingPresets(false);
    }
  }, []);

  // Initialize Supabase session, Skills, and OBS health polling
  useEffect(() => {
    let mounted = true;
    void loadSkills();
    void checkObsHealth();

    const healthInterval = setInterval(() => {
      void checkObsHealth();
    }, 10000);

    let unsubscribeAuth: (() => void) | undefined;
    try {
      const supabase = getSupabaseBrowserClient();

      void supabase.auth.getSession().then(({ data }) => {
        if (!mounted) return;
        const session = data.session;
        setUserEmail(session?.user?.email ?? null);
        setAccessToken(session?.access_token ?? null);
        setAuthReady(true);
        if (session?.access_token) {
          void loadUserConfig(session.access_token, true);
          void loadPresets(session.access_token);
        }
      });

      const { data: listener } = supabase.auth.onAuthStateChange(
        (_event, session) => {
          if (!mounted) return;
          const nextToken = session?.access_token ?? null;
          setUserEmail(session?.user?.email ?? null);
          setAccessToken(nextToken);
          setAuthReady(true);

          if (nextToken) {
            void loadUserConfig(nextToken, true);
            void loadPresets(nextToken);
          } else {
            autoOpenedSettingsRef.current = false;
            setAiConfig(DEFAULT_CONFIG);
            setAiConfigured(false);
            setPresets([]);
          }
        }
      );
      unsubscribeAuth = () => listener.subscription.unsubscribe();
    } catch {
      setAuthReady(true);
    }

    return () => {
      mounted = false;
      clearInterval(healthInterval);
      unsubscribeAuth?.();
    };
  }, [checkObsHealth, loadPresets, loadSkills, loadUserConfig]);

  const handleSignOut = async () => {
    try {
      const supabase = getSupabaseBrowserClient();
      await supabase.auth.signOut();
      setMessages([]);
      setApprovalStates({});
      showToast('已安全退出登录');
    } catch (err) {
      showToast(err instanceof Error ? err.message : '退出失败');
    }
  };

  const handleSendPrompt = useCallback(
    async (text: string) => {
      const trimmed = text.trim();
      if (!trimmed || isBusy) return;

      if (!accessToken) {
        setAuthModalOpen(true);
        showToast('请先登录账号以加载个人模型配置');
        return;
      }

      if (!aiConfigured) {
        setSettingsOpen(true);
        showToast('请先在“API 设置”中填写模型提供商与 API Key');
        return;
      }

      clearError();
      setInputText('');
      await sendMessage({ text: trimmed });
    },
    [accessToken, aiConfigured, clearError, isBusy, sendMessage, showToast]
  );

  const handleComposerSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    await handleSendPrompt(inputText);
  };

  const handleApprovalDecision = async (
    approval: PendingApprovalPayload,
    approved: boolean
  ) => {
    if (!accessToken) {
      setAuthModalOpen(true);
      return;
    }

    setApprovalStates((prev) => ({
      ...prev,
      [approval.threadId]: { status: 'submitting' },
    }));

    try {
      const res = await fetch('/api/chat/approve', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${accessToken}`,
        },
        body: JSON.stringify({
          threadId: approval.threadId,
          approved,
        }),
      });
      const data = await res.json();

      if (!res.ok) {
        setApprovalStates((prev) => ({
          ...prev,
          [approval.threadId]: {
            status: 'error',
            message: data.error || '恢复审批工作流失败',
          },
        }));
        return;
      }

      const finalSummary =
        data.agentSummary ||
        data.resultSummary ||
        (approved ? '高风险操作已批准并执行完成。' : '已安全拒绝并中止操作。');

      setApprovalStates((prev) => ({
        ...prev,
        [approval.threadId]: {
          status: approved ? 'approved' : 'rejected',
          message: finalSummary,
        },
      }));

      setMessages((prev) => [
        ...prev,
        {
          id: `approval-res-${approval.threadId}-${Date.now()}`,
          role: 'assistant',
          parts: [
            {
              type: 'text',
              text: `${approved ? '✅ 审批通过并执行完毕' : '🛑 已拒绝高风险操作'}（${approval.toolName}）：\n${finalSummary}`,
            },
          ],
        },
      ]);

      showToast(approved ? '高风险操作已生效' : '已拒绝并安全中止');
      void checkObsHealth();
      if (approval.toolName === 'preset_save_current' || approval.toolName === 'preset_apply') {
        void loadPresets();
      }
    } catch (err) {
      setApprovalStates((prev) => ({
        ...prev,
        [approval.threadId]: {
          status: 'error',
          message: err instanceof Error ? err.message : '审批请求异常',
        },
      }));
    }
  };

  const renderToolPart = (part: DynamicToolUIPart) => {
    const outObj =
      part.state === 'output-available' &&
      part.output &&
      typeof part.output === 'object'
        ? (part.output as Record<string, unknown>)
        : null;
    const isAwaiting = outObj?.status === 'awaiting_approval';
    const riskLevel =
      outObj?.riskLevel === 'high' || outObj?.riskLevel === 'low'
        ? (outObj.riskLevel as 'low' | 'high')
        : null;

    let statusBadge = <span className="badge badge--info">执行中...</span>;
    if (part.state === 'output-error') {
      statusBadge = <span className="badge badge--danger">失败</span>;
    } else if (isAwaiting) {
      statusBadge = <span className="badge badge--high">等待审批</span>;
    } else if (part.state === 'output-available') {
      statusBadge = <span className="badge badge--low">已完成</span>;
    }

    return (
      <details key={part.toolCallId} className="tool-card">
        <summary className="tool-card__summary">
          <span className="tool-card__left">
            <span>⚙</span>
            <span className="tool-card__name">{part.toolName}</span>
            {riskLevel && (
              <span
                className={`badge ${riskLevel === 'high' ? 'badge--high' : 'badge--low'}`}
              >
                {riskLevel === 'high' ? '高风险' : '低风险'}
              </span>
            )}
          </span>
          {statusBadge}
        </summary>
        <div className="tool-card__body">
          <div className="tool-card__section-title">调用参数 (Input)</div>
          <pre className="tool-card__code">
            {formatJsonPreview(part.input ?? {})}
          </pre>

          {part.state === 'output-available' && (
            <>
              <div className="tool-card__section-title">执行结果 (Output)</div>
              {typeof outObj?.summary === 'string' && (
                <div style={{ fontSize: 12, color: '#e2e8f0' }}>
                  {outObj.summary}
                </div>
              )}
              <pre className="tool-card__code">
                {formatJsonPreview(outObj?.data ?? part.output)}
              </pre>
            </>
          )}

          {part.state === 'output-error' && (
            <>
              <div className="tool-card__section-title">错误信息</div>
              <div className="alert alert--error" style={{ marginBottom: 0 }}>
                {part.errorText || '工具执行异常'}
              </div>
            </>
          )}
        </div>
      </details>
    );
  };

  const renderApprovalCard = (approval: PendingApprovalPayload) => {
    const resolution = approvalStates[approval.threadId];
    const resolvedApproved = resolution?.status === 'approved';
    const resolvedRejected = resolution?.status === 'rejected';
    const submitting = resolution?.status === 'submitting';

    return (
      <div
        key={`approval-${approval.threadId}`}
        className={`approval-card ${
          resolvedApproved
            ? 'approval-card--approved'
            : resolvedRejected
              ? 'approval-card--rejected'
              : ''
        }`}
      >
        <div className="approval-card__head">
          <span className="approval-card__title">
            {resolvedApproved
              ? '✅ 已批准执行'
              : resolvedRejected
                ? '🛑 已拒绝操作'
                : '⚠ 高风险操作审批确认'}
          </span>
          <span className="badge badge--high">
            LangGraph interrupt
          </span>
        </div>

        <div className="approval-card__row">
          <strong>拟调用工具：</strong>
          <code>{approval.toolName}</code>
        </div>
        <div className="approval-card__row">
          <strong>参数摘要：</strong>
          {approval.argsSummary}
        </div>
        <div className="approval-card__row">
          <strong>影响说明：</strong>
          {approval.impactSummary}
        </div>

        {resolution?.status === 'error' && resolution.message && (
          <div className="alert alert--error" style={{ marginBottom: 0 }}>
            {resolution.message}
          </div>
        )}

        {!resolvedApproved && !resolvedRejected ? (
          <div className="approval-card__actions">
            <button
              type="button"
              className="btn btn--success btn--sm"
              disabled={submitting}
              onClick={() => void handleApprovalDecision(approval, true)}
            >
              {submitting ? '恢复执行中...' : '✓ 批准执行'}
            </button>
            <button
              type="button"
              className="btn btn--danger btn--sm"
              disabled={submitting}
              onClick={() => void handleApprovalDecision(approval, false)}
            >
              ✕ 拒绝
            </button>
          </div>
        ) : (
          resolution?.message && (
            <div className="field__hint" style={{ color: '#cbd5e1' }}>
              {resolution.message}
            </div>
          )
        )}
      </div>
    );
  };

  const activeSkillsCount = enabledSkillIds.length;

  return (
    <div className="ai-shell">
      {/* 1. 顶部状态栏 */}
      <header className="ai-topbar">
        <div className="ai-topbar__row">
          <div className="ai-brand">
            <span className="ai-brand__diamond" aria-hidden="true">
              ◆
            </span>
            <h1 className="ai-brand__title">OBS AI 副驾驶</h1>
          </div>

          <button
            type="button"
            className="ai-pill"
            onClick={() => void checkObsHealth(aiConfig.obsBackendUrl)}
            title={
              obsHealth.online
                ? `Java OBS 后端在线 (${obsHealth.obsBackendUrl}) · WS 浏览器源: ${obsHealth.connectedClients} · ${obsHealth.latencyMs ?? 0}ms`
                : `Java OBS 后端离线 (${obsHealth.obsBackendUrl})：${obsHealth.error || '无法连接'}`
            }
          >
            <span
              className={`ai-dot ${
                obsHealth.online ? 'ai-dot--online' : 'ai-dot--offline'
              }`}
            />
            <span>
              OBS 8080 {obsHealth.online ? `· WS ${obsHealth.connectedClients}` : '离线'}
            </span>
          </button>
        </div>

        <div className="ai-topbar__row">
          <div style={{ display: 'flex', alignItems: 'center', gap: 4, minWidth: 0 }}>
            {userEmail ? (
              <>
                <span className="ai-pill ai-pill--account" title={userEmail}>
                  👤 {userEmail}
                </span>
                <button
                  type="button"
                  className="ai-pill"
                  onClick={() => void handleSignOut()}
                  title="退出当前账号"
                >
                  退出
                </button>
              </>
            ) : (
              <button
                type="button"
                className="ai-pill ai-pill--warn"
                onClick={() => setAuthModalOpen(true)}
                disabled={!authReady}
              >
                🔐 登录 / 注册
              </button>
            )}
          </div>

          <div className="ai-topbar__actions">
            <button
              type="button"
              className={`ai-pill ${userEmail && !aiConfigured ? 'ai-pill--warn' : ''}`}
              onClick={() => {
                if (!userEmail) {
                  setAuthModalOpen(true);
                  return;
                }
                setSettingsOpen(true);
              }}
              title="配置个人模型提供商、Base URL 与加密 API Key"
            >
              ⚙ {aiConfigured ? aiConfig.modelId.slice(0, 12) : 'API 设置'}
            </button>

            <button
              type="button"
              className="ai-pill"
              onClick={() => setSkillsOpen(true)}
              title="查看与热加载 ai-assistant/skills/"
            >
              ⚡ Skills ({activeSkillsCount})
            </button>

            <button
              type="button"
              className="ai-pill"
              onClick={() => {
                if (!userEmail) {
                  setAuthModalOpen(true);
                  return;
                }
                void loadPresets();
                setPresetsOpen(true);
              }}
              title="查看、保存或恢复云端 OBS 预设"
            >
              ☁ 预设
            </button>
          </div>
        </div>
      </header>

      {/* 2. 主对话流（Vercel AI SDK useChat） */}
      <main className="ai-feed" aria-live="polite">
        {messages.length === 0 ? (
          <div className="ai-empty">
            <h2 className="ai-empty__title">自然语言操控您的 OBS 直播挂件</h2>
            <p className="ai-empty__desc">
              由 Pi Agent Harness + pi-ai 多模型路由 + LangGraph 风险审批流驱动，实时对接 Java OBS 后端。
            </p>
            <ul className="ai-empty__list">
              <li>低风险指令（换主题、开 PK、调倒计时、防刷屏、存预设）自动生效</li>
              <li>高风险指令（重置计时/PK、换房断连、清空屏蔽词、覆盖应用预设）弹出审批卡确认</li>
              <li>点击下方快捷胶囊即可一键体验常用场景</li>
            </ul>
            {!userEmail && (
              <button
                type="button"
                className="btn btn--primary btn--sm"
                onClick={() => setAuthModalOpen(true)}
              >
                立即登录 / 注册开始使用
              </button>
            )}
          </div>
        ) : (
          messages.map((msg) => (
            <div
              key={msg.id}
              className={`msg ${msg.role === 'user' ? 'msg--user' : 'msg--assistant'}`}
            >
              {msg.parts.map((part, idx) => {
                if (part.type === 'text') {
                  if (!part.text.trim()) return null;
                  return (
                    <div key={`${msg.id}-t-${idx}`} className="msg__bubble">
                      {part.text}
                    </div>
                  );
                }
                if (part.type === 'dynamic-tool') {
                  return renderToolPart(part as DynamicToolUIPart);
                }
                if (part.type === 'data-approval') {
                  return renderApprovalCard(part.data as PendingApprovalPayload);
                }
                return null;
              })}
            </div>
          ))
        )}

        {error && (
          <div className="alert alert--error" style={{ marginBottom: 0 }}>
            请求异常：{error.message}
          </div>
        )}

        {isBusy && (
          <div className="msg__meta">AI 副驾驶正在思考与调度 OBS 工具...</div>
        )}

        <div ref={feedEndRef} />
      </main>

      {/* 3. 快捷指令胶囊 */}
      <div className="ai-chips" aria-label="快捷指令">
        {QUICK_CHIPS.map((chip) => (
          <button
            key={chip.label}
            type="button"
            className="ai-chip"
            disabled={isBusy}
            onClick={() => void handleSendPrompt(chip.prompt)}
          >
            {chip.label}
          </button>
        ))}
      </div>

      {/* 4. 底部输入区 */}
      <form className="ai-composer" onSubmit={handleComposerSubmit}>
        <textarea
          className="ai-composer__input"
          rows={1}
          placeholder={
            userEmail
              ? '输入自然语言指令，例如：开一局 5 分钟猫猫 vs 狗狗 PK...'
              : '请先登录并配置 API Key...'
          }
          value={inputText}
          onChange={(e) => setInputText(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Enter' && !e.shiftKey) {
              e.preventDefault();
              void handleSendPrompt(inputText);
            }
          }}
        />
        {isBusy ? (
          <button
            type="button"
            className="btn btn--danger btn--sm"
            onClick={() => stop()}
          >
            停止
          </button>
        ) : (
          <button
            type="submit"
            className="btn btn--primary btn--sm"
            disabled={!inputText.trim()}
          >
            发送
          </button>
        )}
      </form>

      {/* Modals & Drawers */}
      <AuthModal
        open={authModalOpen}
        onClose={() => setAuthModalOpen(false)}
        onAuthenticated={() => showToast('登录成功')}
      />

      <SettingsDrawer
        open={settingsOpen}
        onClose={() => setSettingsOpen(false)}
        accessToken={accessToken}
        initialConfig={aiConfig}
        onSaved={(cfg, configured) => {
          setAiConfig(cfg);
          setAiConfigured(configured);
          void checkObsHealth(cfg.obsBackendUrl);
          showToast('个人模型与 OBS 设置已保存');
        }}
      />

      <SkillsDrawer
        open={skillsOpen}
        onClose={() => setSkillsOpen(false)}
        skills={skills}
        disabledSkillIds={disabledSkillIds}
        rescanning={rescanningSkills}
        lastScannedAt={skillsLastScannedAt}
        onToggleSkill={(id) =>
          setDisabledSkillIds((prev) =>
            prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]
          )
        }
        onRescan={() => void handleRescanSkills()}
      />

      <PresetsDrawer
        open={presetsOpen}
        onClose={() => setPresetsOpen(false)}
        accessToken={accessToken}
        presets={presets}
        loading={loadingPresets}
        onRefresh={() => loadPresets()}
        onObsApplied={(msg) => {
          showToast(msg);
          void checkObsHealth();
        }}
      />

      {toast && (
        <div className="toast-bar" role="status">
          {toast}
        </div>
      )}
    </div>
  );
}
