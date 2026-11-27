import crypto from 'node:crypto';
import { NextResponse } from 'next/server';
import {
  createUIMessageStream,
  createUIMessageStreamResponse,
  type UIMessage,
} from 'ai';
import { runObsAgentTurn, type ChatTurnMessage } from '@/agent/obs-agent';
import {
  requireAuthenticatedUser,
  UnauthorizedError,
} from '@/lib/supabase-server';
import type { PendingApprovalPayload } from '@/lib/types';
import { loadUserAiConfig } from '@/lib/user-config-service';

export const runtime = 'nodejs';
export const dynamic = 'force-dynamic';

type ObsAssistantUIMessage = UIMessage<
  unknown,
  {
    approval: PendingApprovalPayload;
  }
>;

interface IncomingChatMessage {
  role?: string;
  content?: unknown;
  parts?: Array<{ type?: string; text?: string }>;
}

function extractTextFromIncomingMessage(msg: IncomingChatMessage): string {
  if (Array.isArray(msg.parts)) {
    const joined = msg.parts
      .filter((p) => p?.type === 'text' && typeof p.text === 'string')
      .map((p) => p.text!)
      .join('');
    if (joined.trim()) {
      return joined;
    }
  }
  if (typeof msg.content === 'string') {
    return msg.content;
  }
  return '';
}

export async function POST(request: Request) {
  try {
    const { supabase, user } = await requireAuthenticatedUser(request);
    const loaded = await loadUserAiConfig(supabase, user.id);

    if (!loaded.configured) {
      return NextResponse.json(
        {
          error:
            loaded.decryptError ||
            '请先在右上角“API 设置”中配置您的模型提供商与 API Key。',
          code: 'AI_CONFIG_REQUIRED',
        },
        { status: 400 }
      );
    }

    const body = (await request.json()) as {
      messages?: IncomingChatMessage[];
      enabledSkillIds?: string[];
      disabledSkillIds?: string[];
    };

    const incoming = Array.isArray(body.messages) ? body.messages : [];
    const normalized: ChatTurnMessage[] = incoming
      .filter((m) => m.role === 'user' || m.role === 'assistant')
      .map((m) => ({
        role: m.role as 'user' | 'assistant',
        content: extractTextFromIncomingMessage(m).trim(),
      }))
      .filter((m) => m.content.length > 0);

    const lastUserIdx = [...normalized]
      .reverse()
      .findIndex((m) => m.role === 'user');

    if (lastUserIdx === -1) {
      return NextResponse.json(
        { error: '请求中未找到有效的用户消息。' },
        { status: 400 }
      );
    }

    const actualUserIdx = normalized.length - 1 - lastUserIdx;
    const latestUserMessage = normalized[actualUserIdx].content;
    const history = normalized.slice(0, actualUserIdx).slice(-16);

    const stream = createUIMessageStream<ObsAssistantUIMessage>({
      execute: async ({ writer }) => {
        const messageId = `obs-msg-${crypto.randomUUID()}`;
        let currentTextId: string | null = null;
        let textBlockCounter = 0;

        const closeTextBlock = () => {
          if (currentTextId) {
            writer.write({ type: 'text-end', id: currentTextId });
            currentTextId = null;
          }
        };

        const emitTextDelta = (delta: string) => {
          if (!delta) return;
          if (!currentTextId) {
            textBlockCounter += 1;
            currentTextId = `${messageId}-txt-${textBlockCounter}`;
            writer.write({ type: 'text-start', id: currentTextId });
          }
          writer.write({ type: 'text-delta', id: currentTextId, delta });
        };

        writer.write({ type: 'start', messageId });

        try {
          const result = await runObsAgentTurn({
            modelConfig: {
              provider: loaded.publicConfig.provider,
              baseUrl: loaded.publicConfig.baseUrl,
              modelId: loaded.publicConfig.modelId,
              apiKey: loaded.decryptedApiKey,
            },
            obsBackendUrl: loaded.publicConfig.obsBackendUrl,
            autoApproveLowRisk: loaded.publicConfig.autoApproveLowRisk,
            customSystemPrompt: loaded.publicConfig.customSystemPrompt,
            enabledSkillIds: body.enabledSkillIds,
            disabledSkillIds: body.disabledSkillIds,
            history,
            userMessage: latestUserMessage,
            userId: user.id,
            supabase,
            signal: request.signal,
            callbacks: {
              onTextDelta: (delta) => {
                emitTextDelta(delta);
              },
              onToolStart: (ev) => {
                closeTextBlock();
                writer.write({
                  type: 'tool-input-available',
                  toolCallId: ev.toolCallId,
                  toolName: ev.toolName,
                  input: ev.args,
                  dynamic: true,
                });
              },
              onToolResult: (ev) => {
                if (ev.isError) {
                  writer.write({
                    type: 'tool-output-error',
                    toolCallId: ev.toolCallId,
                    errorText: ev.summary,
                    dynamic: true,
                  });
                } else {
                  writer.write({
                    type: 'tool-output-available',
                    toolCallId: ev.toolCallId,
                    output: {
                      summary: ev.summary,
                      riskLevel: ev.riskLevel,
                      data: ev.data,
                    },
                    dynamic: true,
                  });
                }
              },
              onApprovalRequired: (approval) => {
                closeTextBlock();
                writer.write({
                  type: 'tool-output-available',
                  toolCallId: approval.toolCallId,
                  output: {
                    status: 'awaiting_approval',
                    riskLevel: approval.riskLevel,
                    threadId: approval.threadId,
                    summary: approval.impactSummary,
                  },
                  dynamic: true,
                });
                writer.write({
                  type: 'data-approval',
                  id: approval.approvalId,
                  data: approval,
                });
              },
            },
          });

          closeTextBlock();

          if (result.errorMessage) {
            writer.write({
              type: 'error',
              errorText: result.errorMessage,
            });
          }

          writer.write({ type: 'finish', finishReason: 'stop' });
        } catch (err) {
          closeTextBlock();
          const msg = err instanceof Error ? err.message : String(err);
          writer.write({ type: 'error', errorText: msg });
          writer.write({ type: 'finish', finishReason: 'error' });
        }
      },
      onError: (err) => (err instanceof Error ? err.message : String(err)),
    });

    return createUIMessageStreamResponse({ stream });
  } catch (err) {
    if (err instanceof UnauthorizedError) {
      return NextResponse.json({ error: err.message }, { status: 401 });
    }
    const message = err instanceof Error ? err.message : String(err);
    return NextResponse.json({ error: message }, { status: 500 });
  }
}
