import { NextResponse } from 'next/server';
import { z } from 'zod';
import { ObsBackendClient } from '@/lib/obs-client';
import {
  requireAuthenticatedUser,
  UnauthorizedError,
} from '@/lib/supabase-server';
import { loadUserAiConfig } from '@/lib/user-config-service';

export const runtime = 'nodejs';
export const dynamic = 'force-dynamic';

const createPresetSchema = z.object({
  presetName: z.string().trim().min(1, '预设名称不能为空').max(80),
  description: z.string().trim().max(300).optional(),
});

export async function GET(request: Request) {
  try {
    const { supabase, user } = await requireAuthenticatedUser(request);
    const { data, error } = await supabase
      .from('user_obs_presets')
      .select('id, user_id, preset_name, description, config_snapshot, created_at, updated_at')
      .eq('user_id', user.id)
      .order('updated_at', { ascending: false });

    if (error) {
      return NextResponse.json(
        { error: `加载云端预设失败：${error.message}` },
        { status: 500 }
      );
    }

    return NextResponse.json({ presets: data ?? [] });
  } catch (err) {
    if (err instanceof UnauthorizedError) {
      return NextResponse.json({ error: err.message }, { status: 401 });
    }
    const message = err instanceof Error ? err.message : String(err);
    return NextResponse.json({ error: message }, { status: 500 });
  }
}

export async function POST(request: Request) {
  try {
    const { supabase, user } = await requireAuthenticatedUser(request);
    const body = await request.json();
    const parsed = createPresetSchema.safeParse(body);

    if (!parsed.success) {
      return NextResponse.json(
        { error: parsed.error.issues[0]?.message || '预设参数无效。' },
        { status: 400 }
      );
    }

    const loaded = await loadUserAiConfig(supabase, user.id);
    const obsClient = new ObsBackendClient({
      baseUrl: loaded.publicConfig.obsBackendUrl,
    });

    const snapshot = await obsClient.captureSanitizedSnapshot();

    const { data, error } = await supabase
      .from('user_obs_presets')
      .upsert(
        {
          user_id: user.id,
          preset_name: parsed.data.presetName,
          description: parsed.data.description ?? null,
          config_snapshot: snapshot,
        },
        { onConflict: 'user_id,preset_name' }
      )
      .select('id, user_id, preset_name, description, config_snapshot, created_at, updated_at')
      .single();

    if (error) {
      return NextResponse.json(
        { error: `保存云端预设失败：${error.message}` },
        { status: 500 }
      );
    }

    return NextResponse.json({ ok: true, preset: data });
  } catch (err) {
    if (err instanceof UnauthorizedError) {
      return NextResponse.json({ error: err.message }, { status: 401 });
    }
    const message = err instanceof Error ? err.message : String(err);
    return NextResponse.json({ error: message }, { status: 500 });
  }
}

export async function DELETE(request: Request) {
  try {
    const { supabase, user } = await requireAuthenticatedUser(request);
    const { searchParams } = new URL(request.url);
    const id = searchParams.get('id')?.trim();

    if (!id) {
      return NextResponse.json({ error: '缺少要删除的预设 id 参数。' }, { status: 400 });
    }

    const { error } = await supabase
      .from('user_obs_presets')
      .delete()
      .eq('id', id)
      .eq('user_id', user.id);

    if (error) {
      return NextResponse.json(
        { error: `删除云端预设失败：${error.message}` },
        { status: 500 }
      );
    }

    return NextResponse.json({ ok: true, id });
  } catch (err) {
    if (err instanceof UnauthorizedError) {
      return NextResponse.json({ error: err.message }, { status: 401 });
    }
    const message = err instanceof Error ? err.message : String(err);
    return NextResponse.json({ error: message }, { status: 500 });
  }
}
