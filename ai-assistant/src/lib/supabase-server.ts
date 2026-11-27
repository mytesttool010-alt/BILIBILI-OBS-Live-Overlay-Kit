import { createClient, type SupabaseClient, type User } from '@supabase/supabase-js';

export interface AuthenticatedSupabaseContext {
  supabase: SupabaseClient;
  user: User;
  accessToken: string;
}

export class UnauthorizedError extends Error {
  readonly status = 401;
  constructor(message = '未登录或会话已过期，请重新登录。') {
    super(message);
    this.name = 'UnauthorizedError';
  }
}

export function extractBearerToken(request: Request): string | null {
  const header = request.headers.get('authorization') || request.headers.get('Authorization');
  if (!header) {
    return null;
  }
  const match = /^Bearer\s+(.+)$/i.exec(header.trim());
  return match ? match[1].trim() : null;
}

/**
 * Creates a request-scoped Supabase client bound strictly to the user's JWT.
 * Never uses service_role key — all DB access is enforced by Postgres RLS (auth.uid() = user_id).
 */
export function createUserSupabaseClient(accessToken: string): SupabaseClient {
  const url = process.env.NEXT_PUBLIC_SUPABASE_URL;
  const key = process.env.NEXT_PUBLIC_SUPABASE_PUBLISHABLE_KEY;

  if (!url || !key) {
    throw new Error(
      'Server misconfiguration: NEXT_PUBLIC_SUPABASE_URL or NEXT_PUBLIC_SUPABASE_PUBLISHABLE_KEY is not set.'
    );
  }

  return createClient(url, key, {
    auth: {
      persistSession: false,
      autoRefreshToken: false,
      detectSessionInUrl: false,
    },
    global: {
      headers: {
        Authorization: `Bearer ${accessToken}`,
      },
    },
  });
}

/**
 * Verifies the incoming request's Authorization: Bearer <jwt> header and returns
 * the authenticated user + RLS-bound Supabase client.
 */
export async function requireAuthenticatedUser(
  request: Request
): Promise<AuthenticatedSupabaseContext> {
  const accessToken = extractBearerToken(request);
  if (!accessToken) {
    throw new UnauthorizedError('缺少 Authorization: Bearer <access_token> 请求头，请先登录。');
  }

  const supabase = createUserSupabaseClient(accessToken);
  const { data, error } = await supabase.auth.getUser(accessToken);

  if (error || !data.user) {
    throw new UnauthorizedError('登录凭证无效或已过期，请重新登录。');
  }

  return {
    supabase,
    user: data.user,
    accessToken,
  };
}
