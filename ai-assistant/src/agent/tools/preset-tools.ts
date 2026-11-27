import { z } from 'zod';
import type { ObsConfigSnapshot } from '@/lib/types';
import { defineObsTool } from './types';

export const presetSaveCurrentSchema = z.object({
  presetName: z.string().trim().min(1).max(80).describe('预设名称，例如“极简深夜模式”或“猫狗PK预设”'),
  description: z.string().trim().max(300).optional().describe('可选的预设用途描述'),
});

export const presetSaveCurrentTool = defineObsTool({
  name: 'preset_save_current',
  label: '保存当前 OBS 配置为云端预设',
  description:
    '抓取当前 Java OBS 后端五大模块的完整状态快照（自动剔除任何敏感 B 站 Cookie），并保存到当前登录用户的 Supabase public.user_obs_presets 表中（同名自动更新）。',
  schema: presetSaveCurrentSchema,
  riskLevel: 'low',
  describeImpact: (input) =>
    `抓取当前 OBS 配置快照（已自动剔除敏感 Cookie）并保存到云端预设「${input.presetName}」。`,
  summarizeArgs: (input) =>
    `预设名=「${input.presetName}」${input.description ? `（${input.description}）` : ''}`,
  execute: async (input, { obsClient, supabase, userId }) => {
    if (!supabase) {
      throw new Error('缺少已认证的 Supabase 会话，无法保存云端预设。');
    }

    const snapshot = await obsClient.captureSanitizedSnapshot();

    const { data, error } = await supabase
      .from('user_obs_presets')
      .upsert(
        {
          user_id: userId,
          preset_name: input.presetName,
          description: input.description ?? null,
          config_snapshot: snapshot,
        },
        { onConflict: 'user_id,preset_name' }
      )
      .select('id, preset_name, description, updated_at')
      .single();

    if (error) {
      throw new Error(`保存云端预设失败：${error.message}`);
    }

    return {
      summary: `已将当前 OBS 配置保存为云端预设「${input.presetName}」（已剔除敏感 Cookie）。`,
      data: {
        preset: data,
        capturedModules: Object.keys(snapshot).filter((k) => k !== 'capturedAt'),
      },
    };
  },
});

export const presetApplySchema = z.object({
  presetName: z.string().trim().min(1).max(80).describe('要恢复并下发的云端预设名称'),
});

export const presetApplyTool = defineObsTool({
  name: 'preset_apply',
  label: '加载并应用云端 OBS 预设',
  description:
    '高风险操作：从当前登录用户的 Supabase public.user_obs_presets 中按名称读取配置快照，并批量下发到 Java OBS 后端覆盖外观、计时器、PK、弹幕过滤与音乐设置，需人工审批。',
  schema: presetApplySchema,
  riskLevel: 'high',
  describeImpact: (input) =>
    `将从云端加载预设「${input.presetName}」并批量覆盖当前 OBS 的视觉风格、计时器、PK 规则、弹幕过滤及音乐配置，属于高风险操作。`,
  summarizeArgs: (input) => `应用云端预设=「${input.presetName}」`,
  execute: async (input, { obsClient, supabase, userId }) => {
    if (!supabase) {
      throw new Error('缺少已认证的 Supabase 会话，无法读取云端预设。');
    }

    const { data, error } = await supabase
      .from('user_obs_presets')
      .select('id, preset_name, description, config_snapshot, updated_at')
      .eq('user_id', userId)
      .eq('preset_name', input.presetName)
      .maybeSingle();

    if (error) {
      throw new Error(`读取云端预设失败：${error.message}`);
    }
    if (!data) {
      throw new Error(`未找到名为「${input.presetName}」的云端预设，请先确认名称。`);
    }

    const snapshot = (data.config_snapshot || {}) as ObsConfigSnapshot;
    const applyResult = await obsClient.applySnapshot(snapshot);

    return {
      summary: `已将云端预设「${data.preset_name}」批量应用到 OBS（生效模块：${applyResult.appliedSections.join('、') || '无'}）${applyResult.warnings.length > 0 ? `；部分告警：${applyResult.warnings.join('; ')}` : ''}。`,
      data: {
        presetId: data.id,
        presetName: data.preset_name,
        ...applyResult,
      },
    };
  },
});
