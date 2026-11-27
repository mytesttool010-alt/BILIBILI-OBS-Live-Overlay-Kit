import { NextResponse } from 'next/server';
import { z } from 'zod';
import { testModelConnectivity } from '@/lib/model-provider';
import {
  requireAuthenticatedUser,
  UnauthorizedError,
} from '@/lib/supabase-server';
import { loadUserAiConfig } from '@/lib/user-config-service';

export const runtime = 'nodejs';
export const dynamic = 'force-dynamic';

const testConfigSchema = z.object({
  provider: z
    .enum(['openai', 'anthropic', 'google', 'openai-compatible'])
    .optional(),
  baseUrl: z.string().trim().max(500).optional(),
  modelId: z.string().trim().max(200).optional(),
  apiKey: z.string().trim().max(1000).optional(),
});

export async function POST(request: Request) {
  try {
    const { supabase, user } = await requireAuthenticatedUser(request);
    const rawBody = await request.json().catch(() => ({}));
    const parsed = testConfigSchema.safeParse(rawBody);

    if (!parsed.success) {
      return NextResponse.json(
        { ok: false, error: '连通性测试参数无效。' },
        { status: 400 }
      );
    }

    const saved = await loadUserAiConfig(supabase, user.id);
    const provider = parsed.data.provider ?? saved.publicConfig.provider;
    const baseUrl =
      parsed.data.baseUrl !== undefined
        ? parsed.data.baseUrl
        : saved.publicConfig.baseUrl;
    const modelId = parsed.data.modelId?.trim() || saved.publicConfig.modelId;
    const apiKey = parsed.data.apiKey?.trim() || saved.decryptedApiKey;

    const result = await testModelConnectivity({
      provider,
      baseUrl,
      modelId,
      apiKey,
    });

    return NextResponse.json(result, { status: result.ok ? 200 : 400 });
  } catch (err) {
    if (err instanceof UnauthorizedError) {
      return NextResponse.json({ ok: false, error: err.message }, { status: 401 });
    }
    const message = err instanceof Error ? err.message : String(err);
    return NextResponse.json({ ok: false, error: message }, { status: 500 });
  }
}
