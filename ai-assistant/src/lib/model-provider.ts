import {
  createModels,
  createProvider,
  contentText,
  envApiKeyAuth,
  type Api,
  type Model,
  type Models,
} from '@earendil-works/pi-ai';
import { anthropicMessagesApi } from '@earendil-works/pi-ai/api/anthropic-messages.lazy';
import { googleGenerativeAIApi } from '@earendil-works/pi-ai/api/google-generative-ai.lazy';
import { openAICompletionsApi } from '@earendil-works/pi-ai/api/openai-completions.lazy';
import { openAIResponsesApi } from '@earendil-works/pi-ai/api/openai-responses.lazy';
import { anthropicProvider } from '@earendil-works/pi-ai/providers/anthropic';
import { googleProvider } from '@earendil-works/pi-ai/providers/google';
import { openaiProvider } from '@earendil-works/pi-ai/providers/openai';
import type { StreamFn } from '@earendil-works/pi-agent-core';
import type { ModelProviderKind } from './types';

export interface ResolvedModelRuntime {
  models: Models;
  model: Model<Api>;
  apiKey: string;
  streamFn: StreamFn;
}

export interface ModelProviderConfigInput {
  provider: ModelProviderKind;
  modelId: string;
  apiKey: string;
  baseUrl?: string | null;
}

const ZERO_COST = {
  input: 0,
  output: 0,
  cacheRead: 0,
  cacheWrite: 0,
};

function normalizeBaseUrl(raw?: string | null): string | undefined {
  const trimmed = (raw || '').trim();
  if (!trimmed) {
    return undefined;
  }
  return trimmed.replace(/\/+$/, '');
}

function buildCustomOpenAICompatibleModel(
  providerId: string,
  modelId: string,
  baseUrl: string
): Model<'openai-completions'> {
  return {
    id: modelId,
    name: modelId,
    api: 'openai-completions',
    provider: providerId,
    baseUrl,
    reasoning: false,
    input: ['text'],
    cost: ZERO_COST,
    contextWindow: 128000,
    maxTokens: 8192,
  };
}

function buildCustomAnthropicModel(
  modelId: string,
  baseUrl: string
): Model<'anthropic-messages'> {
  return {
    id: modelId,
    name: modelId,
    api: 'anthropic-messages',
    provider: 'anthropic',
    baseUrl,
    reasoning: false,
    input: ['text'],
    cost: ZERO_COST,
    contextWindow: 200000,
    maxTokens: 8192,
  };
}

function buildCustomGoogleModel(
  modelId: string,
  baseUrl: string
): Model<'google-generative-ai'> {
  return {
    id: modelId,
    name: modelId,
    api: 'google-generative-ai',
    provider: 'google',
    baseUrl,
    reasoning: false,
    input: ['text'],
    cost: ZERO_COST,
    contextWindow: 1000000,
    maxTokens: 8192,
  };
}

/**
 * Dynamically builds a pi-ai Models instance, resolved Model<Api>, and Pi Agent StreamFn
 * for the authenticated user's personal provider settings.
 * Never hardcodes API keys.
 */
export function createUserModelRuntime(
  input: ModelProviderConfigInput
): ResolvedModelRuntime {
  const provider = input.provider;
  const modelId = input.modelId.trim();
  const customBaseUrl = normalizeBaseUrl(input.baseUrl);
  const effectiveApiKey = input.apiKey.trim();

  if (!modelId) {
    throw new Error('模型名称（Model ID）不能为空。');
  }
  if (!effectiveApiKey && provider !== 'openai-compatible') {
    throw new Error('请先在“个人 API 与模型设置”中填写对应提供商的 API Key。');
  }
  if (provider === 'openai-compatible' && !customBaseUrl) {
    throw new Error(
      '使用 OpenAI-Compatible 模式时必须填写 Base URL（例如 https://api.deepseek.com/v1 或 http://localhost:11434/v1）。'
    );
  }

  // Local OpenAI-compatible runtimes (e.g. Ollama) often accept any non-empty bearer token.
  const apiKey = effectiveApiKey || 'ollama-local-key';

  const models = createModels();
  let model: Model<Api>;

  if (provider === 'openai') {
    const builtin = openaiProvider();
    const matched = builtin.getModels().find((m) => m.id === modelId);

    if (!customBaseUrl && matched) {
      models.setProvider(builtin);
      model = matched;
    } else {
      const targetBaseUrl = customBaseUrl || 'https://api.openai.com/v1';
      model = buildCustomOpenAICompatibleModel('openai', modelId, targetBaseUrl);
      models.setProvider(
        createProvider({
          id: 'openai',
          name: 'OpenAI (Custom)',
          baseUrl: targetBaseUrl,
          auth: { apiKey: envApiKeyAuth('OpenAI API key', []) },
          models: [model],
          api: {
            'openai-completions': openAICompletionsApi(),
            'openai-responses': openAIResponsesApi(),
          },
        })
      );
    }
  } else if (provider === 'anthropic') {
    const builtin = anthropicProvider();
    const matched = builtin.getModels().find((m) => m.id === modelId);
    const targetBaseUrl = customBaseUrl || 'https://api.anthropic.com';

    if (!customBaseUrl && matched) {
      models.setProvider(builtin);
      model = matched;
    } else {
      model = matched
        ? { ...matched, baseUrl: targetBaseUrl }
        : buildCustomAnthropicModel(modelId, targetBaseUrl);
      models.setProvider(
        createProvider({
          id: 'anthropic',
          name: 'Anthropic',
          baseUrl: targetBaseUrl,
          auth: { apiKey: envApiKeyAuth('Anthropic API key', []) },
          models: [model],
          api: anthropicMessagesApi(),
        })
      );
    }
  } else if (provider === 'google') {
    const builtin = googleProvider();
    const matched = builtin.getModels().find((m) => m.id === modelId);
    const targetBaseUrl =
      customBaseUrl || 'https://generativelanguage.googleapis.com/v1beta';

    if (!customBaseUrl && matched) {
      models.setProvider(builtin);
      model = matched;
    } else {
      model = matched
        ? { ...matched, baseUrl: targetBaseUrl }
        : buildCustomGoogleModel(modelId, targetBaseUrl);
      models.setProvider(
        createProvider({
          id: 'google',
          name: 'Google Gemini',
          baseUrl: targetBaseUrl,
          auth: { apiKey: envApiKeyAuth('Gemini API key', []) },
          models: [model],
          api: googleGenerativeAIApi(),
        })
      );
    }
  } else {
    // openai-compatible (DeepSeek, SiliconFlow, OneAPI, Ollama, vLLM, etc.)
    const targetBaseUrl = customBaseUrl!;
    model = buildCustomOpenAICompatibleModel(
      'openai-compatible',
      modelId,
      targetBaseUrl
    );
    models.setProvider(
      createProvider({
        id: 'openai-compatible',
        name: 'OpenAI Compatible',
        baseUrl: targetBaseUrl,
        auth: { apiKey: envApiKeyAuth('OpenAI-Compatible API key', []) },
        models: [model],
        api: openAICompletionsApi(),
      })
    );
  }

  const streamFn: StreamFn = (targetModel, context, options) => {
    return models.streamSimple(targetModel, context, {
      ...options,
      apiKey: options?.apiKey || apiKey,
    });
  };

  return {
    models,
    model,
    apiKey,
    streamFn,
  };
}

/**
 * Verifies model connectivity with a minimal single-turn prompt via pi-ai.
 */
export async function testModelConnectivity(
  input: ModelProviderConfigInput
): Promise<{
  ok: boolean;
  latencyMs: number;
  replyPreview?: string;
  model: string;
  provider: ModelProviderKind;
  error?: string;
}> {
  const startedAt = Date.now();
  try {
    const runtime = createUserModelRuntime(input);
    const response = await runtime.models.completeSimple(
      runtime.model,
      {
        systemPrompt: 'You are a connectivity probe. Reply briefly with "OK".',
        messages: [
          {
            role: 'user',
            content: 'Ping',
            timestamp: Date.now(),
          },
        ],
      },
      {
        apiKey: runtime.apiKey,
        maxTokens: 24,
        timeoutMs: 15000,
        maxRetries: 0,
      }
    );

    const latencyMs = Date.now() - startedAt;
    if (response.stopReason === 'error' || response.stopReason === 'aborted') {
      return {
        ok: false,
        latencyMs,
        model: input.modelId,
        provider: input.provider,
        error: response.errorMessage || `模型返回异常状态：${response.stopReason}`,
      };
    }

    const replyPreview = contentText(response.content).trim().slice(0, 80) || 'OK';
    return {
      ok: true,
      latencyMs,
      replyPreview,
      model: input.modelId,
      provider: input.provider,
    };
  } catch (err) {
    return {
      ok: false,
      latencyMs: Date.now() - startedAt,
      model: input.modelId,
      provider: input.provider,
      error: err instanceof Error ? err.message : String(err),
    };
  }
}
