'use client';

import { useEffect, useState } from 'react';
import type { ModelProviderKind, UserAiConfigPublic } from '@/lib/types';

interface SettingsDrawerProps {
  open: boolean;
  onClose: () => void;
  accessToken: string | null;
  initialConfig: UserAiConfigPublic;
  onSaved: (config: UserAiConfigPublic, configured: boolean) => void;
}

const PROVIDER_PRESETS: Array<{
  label: string;
  provider: ModelProviderKind;
  baseUrl: string;
  modelId: string;
}> = [
  { label: 'OpenAI', provider: 'openai', baseUrl: '', modelId: 'gpt-4o-mini' },
  {
    label: 'Anthropic',
    provider: 'anthropic',
    baseUrl: '',
    modelId: 'claude-sonnet-4-5',
  },
  {
    label: 'Gemini',
    provider: 'google',
    baseUrl: '',
    modelId: 'gemini-2.5-flash',
  },
  {
    label: 'DeepSeek',
    provider: 'openai-compatible',
    baseUrl: 'https://api.deepseek.com/v1',
    modelId: 'deepseek-chat',
  },
  {
    label: '硅基流动',
    provider: 'openai-compatible',
    baseUrl: 'https://api.siliconflow.cn/v1',
    modelId: 'Qwen/Qwen2.5-72B-Instruct',
  },
  {
    label: '本地 Ollama',
    provider: 'openai-compatible',
    baseUrl: 'http://localhost:11434/v1',
    modelId: 'qwen2.5:7b',
  },
];

export function SettingsDrawer({
  open,
  onClose,
  accessToken,
  initialConfig,
  onSaved,
}: SettingsDrawerProps) {
  const [provider, setProvider] = useState<ModelProviderKind>(initialConfig.provider);
  const [baseUrl, setBaseUrl] = useState(initialConfig.baseUrl);
  const [modelId, setModelId] = useState(initialConfig.modelId);
  const [apiKey, setApiKey] = useState('');
  const [showKey, setShowKey] = useState(false);
  const [obsBackendUrl, setObsBackendUrl] = useState(initialConfig.obsBackendUrl);
  const [autoApproveLowRisk, setAutoApproveLowRisk] = useState(
    initialConfig.autoApproveLowRisk
  );
  const [customSystemPrompt, setCustomSystemPrompt] = useState(
    initialConfig.customSystemPrompt
  );

  const [saving, setSaving] = useState(false);
  const [testing, setTesting] = useState(false);
  const [feedback, setFeedback] = useState<{
    kind: 'success' | 'error' | 'warn';
    text: string;
  } | null>(null);

  useEffect(() => {
    if (open) {
      setProvider(initialConfig.provider);
      setBaseUrl(initialConfig.baseUrl);
      setModelId(initialConfig.modelId);
      setApiKey('');
      setObsBackendUrl(initialConfig.obsBackendUrl);
      setAutoApproveLowRisk(initialConfig.autoApproveLowRisk);
      setCustomSystemPrompt(initialConfig.customSystemPrompt);
      setFeedback(null);
    }
  }, [open, initialConfig]);

  if (!open) return null;

  const handleSave = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!accessToken) {
      setFeedback({ kind: 'error', text: '请先登录账号后再保存个人 API 配置。' });
      return;
    }

    setSaving(true);
    setFeedback(null);
    try {
      const res = await fetch('/api/config', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${accessToken}`,
        },
        body: JSON.stringify({
          provider,
          baseUrl: baseUrl.trim(),
          modelId: modelId.trim(),
          ...(apiKey.trim() ? { apiKey: apiKey.trim() } : {}),
          obsBackendUrl: obsBackendUrl.trim(),
          autoApproveLowRisk,
          customSystemPrompt: customSystemPrompt.trim(),
        }),
      });

      const data = await res.json();
      if (!res.ok) {
        setFeedback({ kind: 'error', text: data.error || '保存失败' });
        return;
      }

      setApiKey('');
      onSaved(data.config, Boolean(data.configured));
      if (data.encryptionWarning) {
        setFeedback({
          kind: 'warn',
          text: `配置已保存，但有安全提示：${data.encryptionWarning}`,
        });
      } else {
        setFeedback({
          kind: 'success',
          text: '个人 AI 与 OBS 配置已加密保存到云端。',
        });
      }
    } catch (err) {
      setFeedback({
        kind: 'error',
        text: err instanceof Error ? err.message : '保存请求失败',
      });
    } finally {
      setSaving(false);
    }
  };

  const handleTestConnectivity = async () => {
    if (!accessToken) {
      setFeedback({ kind: 'error', text: '请先登录账号后再测试模型连通性。' });
      return;
    }

    setTesting(true);
    setFeedback(null);
    try {
      const res = await fetch('/api/config/test', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${accessToken}`,
        },
        body: JSON.stringify({
          provider,
          baseUrl: baseUrl.trim(),
          modelId: modelId.trim(),
          ...(apiKey.trim() ? { apiKey: apiKey.trim() } : {}),
        }),
      });
      const data = await res.json();
      if (data.ok) {
        setFeedback({
          kind: 'success',
          text: `连通性测试通过！（${data.provider} / ${data.model} · ${data.latencyMs}ms · 回复: ${data.replyPreview || 'OK'}）`,
        });
      } else {
        setFeedback({
          kind: 'error',
          text: `连通性测试失败（${data.latencyMs ?? 0}ms）：${data.error || '请检查 Base URL、Model 与 API Key'}`,
        });
      }
    } catch (err) {
      setFeedback({
        kind: 'error',
        text: err instanceof Error ? err.message : '测试请求异常',
      });
    } finally {
      setTesting(false);
    }
  };

  return (
    <div className="drawer-backdrop" role="dialog" aria-modal="true" aria-label="个人 API 与模型设置">
      <div className="drawer-panel">
        <div className="panel-head">
          <h2>个人 API 与模型设置</h2>
          <button type="button" className="btn btn--ghost btn--xs" onClick={onClose}>
            ✕
          </button>
        </div>

        <div className="panel-body">
          {!initialConfig.hasApiKey && initialConfig.provider !== 'openai-compatible' && (
            <div className="alert alert--warn">
              尚未配置个人 API Key。请先填写您的模型提供商密钥并点击「测试连通性」与「保存配置」。
            </div>
          )}

          {feedback && (
            <div className={`alert alert--${feedback.kind}`}>{feedback.text}</div>
          )}

          <div className="field__label" style={{ marginBottom: 6 }}>
            快捷填入提供商模板
          </div>
          <div className="provider-presets">
            {PROVIDER_PRESETS.map((p) => (
              <button
                key={p.label}
                type="button"
                className="btn btn--ghost btn--xs"
                onClick={() => {
                  setProvider(p.provider);
                  setBaseUrl(p.baseUrl);
                  setModelId(p.modelId);
                }}
              >
                {p.label}
              </button>
            ))}
          </div>

          <form onSubmit={handleSave}>
            <label className="field">
              <span className="field__label">模型提供商（pi-ai 动态路由）</span>
              <select
                className="select"
                value={provider}
                onChange={(e) => setProvider(e.target.value as ModelProviderKind)}
              >
                <option value="openai">OpenAI (官方 / 中转)</option>
                <option value="anthropic">Anthropic (Claude)</option>
                <option value="google">Google Gemini</option>
                <option value="openai-compatible">
                  OpenAI-Compatible（DeepSeek / 硅基流动 / OneAPI / Ollama）
                </option>
              </select>
            </label>

            <label className="field">
              <span className="field__label">
                <span>Base URL {provider === 'openai-compatible' ? '（必填）' : '（可选代理地址）'}</span>
              </span>
              <input
                className="input"
                type="url"
                placeholder={
                  provider === 'openai-compatible'
                    ? 'https://api.deepseek.com/v1'
                    : '留空使用官方默认接口'
                }
                value={baseUrl}
                onChange={(e) => setBaseUrl(e.target.value)}
                required={provider === 'openai-compatible'}
              />
            </label>

            <label className="field">
              <span className="field__label">Model ID</span>
              <input
                className="input"
                type="text"
                required
                placeholder="gpt-4o-mini / claude-sonnet-4-5 / gemini-2.5-flash / deepseek-chat"
                value={modelId}
                onChange={(e) => setModelId(e.target.value)}
              />
            </label>

            <label className="field">
              <span className="field__label">
                <span>API Key</span>
                {initialConfig.hasApiKey && (
                  <span className="badge badge--low">
                    已保存: {initialConfig.apiKeyHint || '已加密'}
                  </span>
                )}
              </span>
              <div className="inline-input-row">
                <input
                  className="input"
                  type={showKey ? 'text' : 'password'}
                  autoComplete="off"
                  placeholder={
                    initialConfig.hasApiKey
                      ? '留空保留已加密密钥；填写则覆盖更新'
                      : provider === 'openai-compatible'
                        ? '本地 Ollama 可留空；远程服务必填'
                        : 'sk-...'
                  }
                  value={apiKey}
                  onChange={(e) => setApiKey(e.target.value)}
                />
                <button
                  type="button"
                  className="btn btn--ghost btn--sm"
                  onClick={() => setShowKey((v) => !v)}
                  title="显示或隐藏 API Key"
                >
                  {showKey ? '隐' : '显'}
                </button>
              </div>
              <span className="field__hint">
                密钥使用服务端 AES-256-GCM 加密落库，前端永不回显明文。
              </span>
            </label>

            <label className="field">
              <span className="field__label">Java OBS 后端地址</span>
              <input
                className="input"
                type="url"
                required
                value={obsBackendUrl}
                onChange={(e) => setObsBackendUrl(e.target.value)}
              />
            </label>

            <div className="switch-row">
              <span>低风险工具自动执行（高风险始终需审批）</span>
              <input
                type="checkbox"
                checked={autoApproveLowRisk}
                onChange={(e) => setAutoApproveLowRisk(e.target.checked)}
              />
            </div>

            <label className="field">
              <span className="field__label">自定义主播人设 / 系统提示词（可选）</span>
              <textarea
                className="textarea"
                placeholder="例如：我是像素独立游戏主播，偏好极简风格与简洁口播提示..."
                value={customSystemPrompt}
                onChange={(e) => setCustomSystemPrompt(e.target.value)}
              />
            </label>

            <div className="row-2">
              <button
                type="button"
                className="btn btn--secondary"
                disabled={testing || saving}
                onClick={handleTestConnectivity}
              >
                {testing ? '测试中...' : '⚡ 测试连通性'}
              </button>
              <button
                type="submit"
                className="btn btn--primary"
                disabled={saving || testing}
              >
                {saving ? '保存中...' : '保存配置'}
              </button>
            </div>
          </form>
        </div>
      </div>
    </div>
  );
}
