'use client';

import { useState } from 'react';
import type { UserObsPresetRecord } from '@/lib/types';

interface PresetsDrawerProps {
  open: boolean;
  onClose: () => void;
  accessToken: string | null;
  presets: UserObsPresetRecord[];
  loading: boolean;
  onRefresh: () => Promise<void>;
  onObsApplied: (message: string) => void;
}

export function PresetsDrawer({
  open,
  onClose,
  accessToken,
  presets,
  loading,
  onRefresh,
  onObsApplied,
}: PresetsDrawerProps) {
  const [presetName, setPresetName] = useState('');
  const [description, setDescription] = useState('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [feedback, setFeedback] = useState<{
    kind: 'success' | 'error';
    text: string;
  } | null>(null);

  if (!open) return null;

  const handleSaveCurrent = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!accessToken) {
      setFeedback({ kind: 'error', text: '请先登录后再保存云端预设。' });
      return;
    }
    if (!presetName.trim()) {
      setFeedback({ kind: 'error', text: '请填写预设名称。' });
      return;
    }

    setSaving(true);
    setFeedback(null);
    try {
      const res = await fetch('/api/presets', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${accessToken}`,
        },
        body: JSON.stringify({
          presetName: presetName.trim(),
          description: description.trim() || undefined,
        }),
      });
      const data = await res.json();
      if (!res.ok) {
        setFeedback({ kind: 'error', text: data.error || '保存预设失败' });
        return;
      }
      setPresetName('');
      setDescription('');
      setFeedback({ kind: 'success', text: `已保存云端预设「${data.preset.preset_name}」。` });
      await onRefresh();
    } catch (err) {
      setFeedback({
        kind: 'error',
        text: err instanceof Error ? err.message : '保存失败',
      });
    } finally {
      setSaving(false);
    }
  };

  const handleApply = async (preset: UserObsPresetRecord) => {
    if (!accessToken) return;
    setBusyId(preset.id);
    setFeedback(null);
    try {
      const res = await fetch('/api/presets/apply', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${accessToken}`,
        },
        body: JSON.stringify({ id: preset.id }),
      });
      const data = await res.json();
      if (!res.ok) {
        setFeedback({ kind: 'error', text: data.error || '恢复应用预设失败' });
        return;
      }
      setFeedback({ kind: 'success', text: data.summary || `已恢复预设「${preset.preset_name}」` });
      onObsApplied(data.summary || `已应用预设「${preset.preset_name}」`);
    } catch (err) {
      setFeedback({
        kind: 'error',
        text: err instanceof Error ? err.message : '应用失败',
      });
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (preset: UserObsPresetRecord) => {
    if (!accessToken) return;
    setBusyId(preset.id);
    setFeedback(null);
    try {
      const res = await fetch(`/api/presets?id=${encodeURIComponent(preset.id)}`, {
        method: 'DELETE',
        headers: { Authorization: `Bearer ${accessToken}` },
      });
      const data = await res.json();
      if (!res.ok) {
        setFeedback({ kind: 'error', text: data.error || '删除失败' });
        return;
      }
      setFeedback({ kind: 'success', text: `已删除预设「${preset.preset_name}」。` });
      await onRefresh();
    } catch (err) {
      setFeedback({
        kind: 'error',
        text: err instanceof Error ? err.message : '删除失败',
      });
    } finally {
      setBusyId(null);
    }
  };

  return (
    <div className="drawer-backdrop" role="dialog" aria-modal="true" aria-label="云端 OBS 预设抽屉">
      <div className="drawer-panel">
        <div className="panel-head">
          <h2>云端 OBS 预设（{presets.length}）</h2>
          <button type="button" className="btn btn--ghost btn--xs" onClick={onClose}>
            ✕
          </button>
        </div>

        <div className="panel-body">
          {!accessToken ? (
            <div className="alert alert--warn">登录后即可在 Supabase 云端一键备份与恢复个人 OBS 全套配置预设。</div>
          ) : (
            <>
              {feedback && (
                <div className={`alert alert--${feedback.kind}`}>{feedback.text}</div>
              )}

              <form onSubmit={handleSaveCurrent} style={{ marginBottom: 14 }}>
                <label className="field">
                  <span className="field__label">抓取当前 OBS 配置并保存为新预设</span>
                  <input
                    className="input"
                    type="text"
                    required
                    placeholder="例如：极简深夜单机 / 猫狗互动PK"
                    value={presetName}
                    onChange={(e) => setPresetName(e.target.value)}
                  />
                </label>
                <label className="field">
                  <input
                    className="input"
                    type="text"
                    placeholder="可选描述（自动剔除敏感 B 站 Cookie）"
                    value={description}
                    onChange={(e) => setDescription(e.target.value)}
                  />
                </label>
                <button
                  type="submit"
                  className="btn btn--primary btn--block"
                  disabled={saving}
                >
                  {saving ? '抓取保存中...' : '☁ 保存当前 OBS 配置快照'}
                </button>
              </form>

              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
                <span className="field__label">我的云端预设</span>
                <button
                  type="button"
                  className="btn btn--ghost btn--xs"
                  disabled={loading}
                  onClick={() => void onRefresh()}
                >
                  ↻ 刷新
                </button>
              </div>

              {presets.length === 0 ? (
                <div className="field__hint">暂无云端预设，可在上方保存当前 OBS 配置，或在对话中直接说“保存当前配置到云端”。</div>
              ) : (
                presets.map((preset) => {
                  const snapshotKeys = Object.keys(preset.config_snapshot || {}).filter(
                    (k) => k !== 'capturedAt'
                  );
                  return (
                    <div key={preset.id} className="preset-item">
                      <div className="item-head">
                        <span className="item-title">{preset.preset_name}</span>
                        <span className="field__hint">
                          {new Date(preset.updated_at).toLocaleDateString()}
                        </span>
                      </div>
                      {preset.description && (
                        <p className="item-desc">{preset.description}</p>
                      )}
                      {snapshotKeys.length > 0 && (
                        <div className="tag-row">
                          {snapshotKeys.map((mod) => (
                            <span key={mod} className="mini-tag">
                              {mod}
                            </span>
                          ))}
                        </div>
                      )}
                      <div className="row-2">
                        <button
                          type="button"
                          className="btn btn--success btn--xs"
                          disabled={busyId === preset.id}
                          onClick={() => void handleApply(preset)}
                        >
                          {busyId === preset.id ? '应用中...' : '▶ 恢复应用'}
                        </button>
                        <button
                          type="button"
                          className="btn btn--ghost btn--xs"
                          disabled={busyId === preset.id}
                          onClick={() => void handleDelete(preset)}
                        >
                          删除
                        </button>
                      </div>
                    </div>
                  );
                })
              )}
            </>
          )}
        </div>
      </div>
    </div>
  );
}
