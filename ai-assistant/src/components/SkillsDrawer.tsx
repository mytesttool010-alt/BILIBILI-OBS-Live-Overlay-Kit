'use client';

import type { SkillDefinition } from '@/lib/types';

interface SkillsDrawerProps {
  open: boolean;
  onClose: () => void;
  skills: SkillDefinition[];
  disabledSkillIds: string[];
  rescanning: boolean;
  lastScannedAt: string | null;
  onToggleSkill: (skillId: string) => void;
  onRescan: () => void;
}

export function SkillsDrawer({
  open,
  onClose,
  skills,
  disabledSkillIds,
  rescanning,
  lastScannedAt,
  onToggleSkill,
  onRescan,
}: SkillsDrawerProps) {
  if (!open) return null;

  const disabledSet = new Set(disabledSkillIds);

  return (
    <div className="drawer-backdrop" role="dialog" aria-modal="true" aria-label="动态 Skills 管理">
      <div className="drawer-panel">
        <div className="panel-head">
          <h2>动态 Skills（{skills.length - disabledSkillIds.length}/{skills.length}）</h2>
          <button type="button" className="btn btn--ghost btn--xs" onClick={onClose}>
            ✕
          </button>
        </div>

        <div className="panel-body">
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 10, gap: 6 }}>
            <span className="field__hint">
              目录：<code>ai-assistant/skills/*/SKILL.md</code>
            </span>
            <button
              type="button"
              className="btn btn--primary btn--xs"
              disabled={rescanning}
              onClick={onRescan}
            >
              {rescanning ? '扫描中...' : '↻ 重新扫描 Skills'}
            </button>
          </div>

          {lastScannedAt && (
            <div className="field__hint" style={{ marginBottom: 10 }}>
              上次热扫描：{new Date(lastScannedAt).toLocaleTimeString()}
            </div>
          )}

          {skills.length === 0 ? (
            <div className="alert alert--warn">
              当前未发现任何 Skill。在 <code>ai-assistant/skills/&lt;name&gt;/SKILL.md</code> 新增文件后点击重新扫描即可热挂载。
            </div>
          ) : (
            skills.map((skill) => {
              const enabled = !disabledSet.has(skill.id);
              return (
                <div key={skill.id} className="skill-item">
                  <div className="item-head">
                    <span className="item-title">{skill.name}</span>
                    <label style={{ display: 'inline-flex', alignItems: 'center', gap: 5, fontSize: 11, cursor: 'pointer' }}>
                      <span className={enabled ? 'badge badge--low' : 'badge badge--info'}>
                        {enabled ? '已挂载' : '已停用'}
                      </span>
                      <input
                        type="checkbox"
                        checked={enabled}
                        onChange={() => onToggleSkill(skill.id)}
                        style={{ accentColor: '#3b82f6' }}
                      />
                    </label>
                  </div>

                  <p className="item-desc">{skill.description || '无描述'}</p>

                  {skill.triggers.length > 0 && (
                    <div className="tag-row">
                      {skill.triggers.slice(0, 6).map((t) => (
                        <span key={t} className="mini-tag">
                          #{t}
                        </span>
                      ))}
                    </div>
                  )}

                  {skill.recommendedTools.length > 0 && (
                    <div className="field__hint">
                      推荐工具：{skill.recommendedTools.join(', ')}
                    </div>
                  )}
                </div>
              );
            })
          )}
        </div>
      </div>
    </div>
  );
}
