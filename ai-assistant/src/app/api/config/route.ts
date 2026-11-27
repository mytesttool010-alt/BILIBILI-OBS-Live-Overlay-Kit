import { NextResponse } from 'next/server';
import {
  requireAuthenticatedUser,
  UnauthorizedError,
} from '@/lib/supabase-server';
import {
  loadUserAiConfig,
  saveUserAiConfig,
} from '@/lib/user-config-service';

export const runtime = 'nodejs';
export const dynamic = 'force-dynamic';

export async function GET(request: Request) {
  try {
    const { supabase, user } = await requireAuthenticatedUser(request);
    const loaded = await loadUserAiConfig(supabase, user.id);

    return NextResponse.json({
      config: loaded.publicConfig,
      configured: loaded.configured,
      ...(loaded.decryptError ? { decryptWarning: loaded.decryptError } : {}),
    });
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
    const saved = await saveUserAiConfig(supabase, user.id, body);

    return NextResponse.json({
      ok: true,
      config: saved.publicConfig,
      configured: saved.configured,
      ...(saved.encryptionWarning
        ? { encryptionWarning: saved.encryptionWarning }
        : {}),
    });
  } catch (err) {
    if (err instanceof UnauthorizedError) {
      return NextResponse.json({ error: err.message }, { status: 401 });
    }
    const message = err instanceof Error ? err.message : String(err);
    return NextResponse.json({ error: message }, { status: 400 });
  }
}
