import { NextResponse } from 'next/server';
import { z } from 'zod';
import { ObsBackendClient } from '@/lib/obs-client';
import {
  requireAuthenticatedUser,
  UnauthorizedError,
} from '@/lib/supabase-server';
import type { ObsConfigSnapshot } from '@/lib/types';
import { loadUserAiConfig } from '@/lib/user-config-service';

export const runtime = 'nodejs';
export const dynamic = 'force-dynamic';

const applyPresetSchema = z
  .object({
    id: z.string().min(1).optional(),
    presetName: z.string().min(1).optional(),
  })
  .refine((v) => Boolean(v.id || v.presetName), {
    message: '必须提供 id 或 presetName。',
  });

export async function POST(request: Request) {
  try {
    const { supabase, user } = await requireAuthenticatedUser(request);
    const body = await request.json();
    const parsed = applyPresetSchema.safeParse(body);

    if (!parsed.success) {
      return NextResponse.json(
        { error: parsed.error.issues[0]?.message || '参数无效。' },
        { status: 400 }
      );
    }

    let query = supabase
      .from('user_obs_presets')
      .select('id, preset_name, description, config_snapshot')
      .eq('user_id', user.id);

    if (parsed.data.id) {
      query = query.eq('id', parsed.data.id);
    } else if (parsed.data.presetName) {
      query = query.eq('preset_name', parsed.data.presetName);
    }

    const { data, error } = await query.maybeSingle();
    if (error) {
      return NextResponse.json(
        { error: `查询预设失败：${error.message}` },
        { status: 500 }
      );
    }
    if (!data) {
      return NextResponse.json({ error: '未找到对应的云端预设。' }, { status: 404 });
    }

    const loaded = await loadUserAiConfig(supabase, user.id);
    const obsClient = new ObsBackendClient({
      baseUrl: loaded.publicConfig.obsBackendUrl,
    });

    const snapshot = (data.config_snapshot || {}) as ObsConfigSnapshot;
    const applyResult = await obsClient.applySnapshot(snapshot);

    const summary = `手动一键应用云端预设「${data.preset_name}」（生效模块：${applyResult.appliedSections.join('、') || '无'}）`;
    await supabase
      .from('agent_audit_logs')
      .insert({
        user_id: user.id,
        thread_id: `manual-preset-${data.id}`,
        tool_name: 'preset_apply',
        tool_args: { presetId: data.id, presetName: data.preset_name },
        risk_level: 'high',
        decision: 'approved',
        result_summary: summary,
      })
      .then(() => undefined, () => undefined);

    return NextResponse.json({
      ok: true,
      presetId: data.id,
      presetName: data.preset_name,
      summary,
      ...applyResult,
    });
  } catch (err) {
    if (err instanceof UnauthorizedError) {
      return NextResponse.json({ error: err.message }, { status: 401 });
    }
    const message = err instanceof Error ? err.message : String(err);
    return NextResponse.json({ error: message }, { status: 500 });
  }
}
