import type { SupabaseClient } from '@supabase/supabase-js';
import { z } from 'zod';
import { decryptApiKey, encryptApiKey, maskApiKey } from './crypto';
import type {
  ModelProviderKind,
  UserAiConfigPublic,
  UserAiConfigRecord,
} from './types';

export const DEFAULT_OBS_BACKEND_URL =
  process.env.OBS_BACKEND_URL?.trim() || 'http://localhost:8080';

export const DEFAULT_PUBLIC_CONFIG: UserAiConfigPublic = {
  provider: 'openai',
  baseUrl: '',
  modelId: 'gpt-4o-mini',
  hasApiKey: false,
  apiKeyHint: '',
  obsBackendUrl: DEFAULT_OBS_BACKEND_URL,
  autoApproveLowRisk: true,
  customSystemPrompt: '',
};

export const saveAiConfigSchema = z.object({
  provider: z.enum(['openai', 'anthropic', 'google', 'openai-compatible']),
  baseUrl: z.string().trim().max(500).optional().default(''),
  modelId: z.string().trim().min(1, '请填写模型 ID').max(200),
  apiKey: z.string().trim().max(1000).optional(),
  clearApiKey: z.boolean().optional(),
  obsBackendUrl: z
    .string()
    .trim()
    .url('OBS 后端地址格式无效，请填写如 http://localhost:8080')
    .optional(),
  autoApproveLowRisk: z.boolean().optional().default(true),
  customSystemPrompt: z.string().trim().max(4000).optional().default(''),
});

export interface LoadedUserAiConfig {
  publicConfig: UserAiConfigPublic;
  decryptedApiKey: string;
  configured: boolean;
  decryptError?: string;
}

export async function loadUserAiConfig(
  supabase: SupabaseClient,
  userId: string
): Promise<LoadedUserAiConfig> {
  const { data, error } = await supabase
    .from('user_ai_configs')
    .select(
      'user_id, provider, base_url, model_id, api_key_encrypted, api_key_hint, obs_backend_url, auto_approve_low_risk, custom_system_prompt, updated_at'
    )
    .eq('user_id', userId)
    .maybeSingle();

  if (error) {
    throw new Error(`读取个人 AI 配置失败：${error.message}`);
  }

  if (!data) {
    return {
      publicConfig: { ...DEFAULT_PUBLIC_CONFIG },
      decryptedApiKey: '',
      configured: false,
    };
  }

  const row = data as UserAiConfigRecord;
  let decryptedApiKey = '';
  let decryptError: string | undefined;

  if (row.api_key_encrypted) {
    try {
      decryptedApiKey = decryptApiKey(row.api_key_encrypted);
    } catch (err) {
      decryptError = err instanceof Error ? err.message : String(err);
    }
  }

  const hasApiKey = Boolean(row.api_key_encrypted && !decryptError);
  const provider: ModelProviderKind = row.provider || 'openai';
  const configured =
    Boolean(row.model_id?.trim()) &&
    (hasApiKey ||
      (provider === 'openai-compatible' && Boolean(row.base_url?.trim())));

  return {
    publicConfig: {
      provider,
      baseUrl: row.base_url ?? '',
      modelId: row.model_id || 'gpt-4o-mini',
      hasApiKey,
      apiKeyHint: row.api_key_hint ?? '',
      obsBackendUrl: row.obs_backend_url || DEFAULT_OBS_BACKEND_URL,
      autoApproveLowRisk: row.auto_approve_low_risk ?? true,
      customSystemPrompt: row.custom_system_prompt ?? '',
      updatedAt: row.updated_at,
    },
    decryptedApiKey,
    configured,
    decryptError,
  };
}

export async function saveUserAiConfig(
  supabase: SupabaseClient,
  userId: string,
  rawBody: unknown
): Promise<{
  publicConfig: UserAiConfigPublic;
  configured: boolean;
  encryptionWarning?: string;
}> {
  const parsed = saveAiConfigSchema.safeParse(rawBody);
  if (!parsed.success) {
    const message = parsed.error.issues
      .map((i) => `${i.path.join('.') || 'config'}: ${i.message}`)
      .join('; ');
    throw new Error(message);
  }

  const input = parsed.data;
  if (input.provider === 'openai-compatible' && !input.baseUrl) {
    throw new Error(
      'OpenAI-Compatible 提供商必须填写 Base URL（如 https://api.deepseek.com/v1 或 http://localhost:11434/v1）。'
    );
  }

  // Check existing encrypted key if user didn't send a replacement apiKey
  const { data: existing } = await supabase
    .from('user_ai_configs')
    .select('api_key_encrypted, api_key_hint')
    .eq('user_id', userId)
    .maybeSingle();

  let apiKeyEncrypted: string | null =
    (existing as { api_key_encrypted?: string | null } | null)
      ?.api_key_encrypted ?? null;
  let apiKeyHint: string | null =
    (existing as { api_key_hint?: string | null } | null)?.api_key_hint ?? null;
  let encryptionWarning: string | undefined;

  if (input.clearApiKey) {
    apiKeyEncrypted = null;
    apiKeyHint = null;
  } else if (input.apiKey && input.apiKey.length > 0) {
    const encrypted = encryptApiKey(input.apiKey);
    apiKeyEncrypted = encrypted.ciphertext;
    apiKeyHint = maskApiKey(input.apiKey);
    encryptionWarning = encrypted.warning;
  }

  const upsertPayload = {
    user_id: userId,
    provider: input.provider,
    base_url: input.baseUrl || null,
    model_id: input.modelId,
    api_key_encrypted: apiKeyEncrypted,
    api_key_hint: apiKeyHint,
    obs_backend_url: input.obsBackendUrl || DEFAULT_OBS_BACKEND_URL,
    auto_approve_low_risk: input.autoApproveLowRisk,
    custom_system_prompt: input.customSystemPrompt || null,
  };

  const { data: saved, error } = await supabase
    .from('user_ai_configs')
    .upsert(upsertPayload, { onConflict: 'user_id' })
    .select(
      'provider, base_url, model_id, api_key_encrypted, api_key_hint, obs_backend_url, auto_approve_low_risk, custom_system_prompt, updated_at'
    )
    .single();

  if (error || !saved) {
    throw new Error(`保存个人 AI 配置失败：${error?.message || '未知错误'}`);
  }

  const hasApiKey = Boolean(saved.api_key_encrypted);
  const configured =
    Boolean(saved.model_id) &&
    (hasApiKey ||
      (saved.provider === 'openai-compatible' && Boolean(saved.base_url)));

  return {
    publicConfig: {
      provider: saved.provider as ModelProviderKind,
      baseUrl: saved.base_url ?? '',
      modelId: saved.model_id,
      hasApiKey,
      apiKeyHint: saved.api_key_hint ?? '',
      obsBackendUrl: saved.obs_backend_url || DEFAULT_OBS_BACKEND_URL,
      autoApproveLowRisk: saved.auto_approve_low_risk ?? true,
      customSystemPrompt: saved.custom_system_prompt ?? '',
      updatedAt: saved.updated_at,
    },
    configured,
    encryptionWarning,
  };
}
