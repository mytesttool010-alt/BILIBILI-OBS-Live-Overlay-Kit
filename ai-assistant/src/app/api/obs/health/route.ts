import { NextResponse } from 'next/server';
import { ObsBackendClient } from '@/lib/obs-client';
import {
  createUserSupabaseClient,
  extractBearerToken,
} from '@/lib/supabase-server';
import {
  DEFAULT_OBS_BACKEND_URL,
  loadUserAiConfig,
} from '@/lib/user-config-service';

export const runtime = 'nodejs';
export const dynamic = 'force-dynamic';

export async function GET(request: Request) {
  let obsBackendUrl = DEFAULT_OBS_BACKEND_URL;

  const { searchParams } = new URL(request.url);
  const queryUrl = searchParams.get('obsUrl')?.trim();
  if (queryUrl && /^https?:\/\//i.test(queryUrl)) {
    obsBackendUrl = queryUrl;
  } else {
    const token = extractBearerToken(request);
    if (token) {
      try {
        const supabase = createUserSupabaseClient(token);
        const { data } = await supabase.auth.getUser(token);
        if (data.user) {
          const loaded = await loadUserAiConfig(supabase, data.user.id);
          obsBackendUrl = loaded.publicConfig.obsBackendUrl || obsBackendUrl;
        }
      } catch {
        // Fallback silently to default OBS_BACKEND_URL
      }
    }
  }

  const startedAt = Date.now();
  try {
    const client = new ObsBackendClient({
      baseUrl: obsBackendUrl,
      timeoutMs: 2500,
    });
    const status = await client.getOverlayStatus();
    const visual = (status.visualConfig ?? {}) as Record<string, unknown>;
    return NextResponse.json({
      online: true,
      obsBackendUrl,
      connectedClients:
        typeof status.connectedClients === 'number'
          ? status.connectedClients
          : 0,
      overlayStyle:
        typeof visual.overlayStyle === 'string'
          ? visual.overlayStyle
          : 'default',
      latencyMs: Date.now() - startedAt,
    });
  } catch (err) {
    return NextResponse.json({
      online: false,
      obsBackendUrl,
      connectedClients: 0,
      latencyMs: Date.now() - startedAt,
      error: err instanceof Error ? err.message : String(err),
    });
  }
}
