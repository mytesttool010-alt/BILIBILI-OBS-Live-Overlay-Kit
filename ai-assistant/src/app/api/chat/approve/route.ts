import { NextResponse } from 'next/server';
import { z } from 'zod';
import {
  getPendingApprovalStore,
  resumeToolApprovalGraph,
} from '@/agent/approval-graph';
import { summarizeApprovalOutcomeWithAgent } from '@/agent/obs-agent';
import { ObsBackendClient } from '@/lib/obs-client';
import {
  requireAuthenticatedUser,
  UnauthorizedError,
} from '@/lib/supabase-server';
import { loadUserAiConfig } from '@/lib/user-config-service';

export const runtime = 'nodejs';
export const dynamic = 'force-dynamic';

const approveRequestSchema = z.object({
  threadId: z.string().min(1),
  approved: z.boolean(),
  note: z.string().max(300).optional(),
});

export async function POST(request: Request) {
  try {
    const { supabase, user } = await requireAuthenticatedUser(request);
    const body = await request.json();
    const parsed = approveRequestSchema.safeParse(body);

    if (!parsed.success) {
      return NextResponse.json(
        { error: '审批请求参数无效，需要 threadId 与 approved(boolean)。' },
        { status: 400 }
      );
    }

    const { threadId, approved, note } = parsed.data;
    const pendingStore = getPendingApprovalStore();
    const session = pendingStore.get(threadId);

    if (!session) {
      return NextResponse.json(
        {
          error:
            '未找到待审批的 LangGraph 会话（可能已处理完毕或服务已重启），请重新发起指令。',
        },
        { status: 404 }
      );
    }

    if (session.userId !== user.id) {
      return NextResponse.json(
        { error: '无权操作其他用户的审批请求。' },
        { status: 403 }
      );
    }

    const loadedConfig = await loadUserAiConfig(supabase, user.id);
    const obsClient = new ObsBackendClient({
      baseUrl: session.obsBackendUrl || loadedConfig.publicConfig.obsBackendUrl,
    });

    const finalState = await resumeToolApprovalGraph({
      threadId,
      approved,
      note,
      runtime: {
        obsClient,
        userId: user.id,
        supabase,
      },
    });

    pendingStore.delete(threadId);

    let agentSummary = finalState.resultSummary;
    if (loadedConfig.configured) {
      agentSummary = await summarizeApprovalOutcomeWithAgent({
        modelConfig: {
          provider: loadedConfig.publicConfig.provider,
          baseUrl: loadedConfig.publicConfig.baseUrl,
          modelId: loadedConfig.publicConfig.modelId,
          apiKey: loadedConfig.decryptedApiKey,
        },
        originalPrompt: session.userPrompt,
        finalState,
      });
    }

    return NextResponse.json({
      ok: finalState.status !== 'error',
      threadId,
      approved,
      status: finalState.status,
      decision: finalState.decision,
      toolName: finalState.toolName,
      argsSummary: finalState.argsSummary,
      resultSummary: finalState.resultSummary,
      resultData: finalState.resultData,
      errorMessage: finalState.errorMessage,
      agentSummary,
    });
  } catch (err) {
    if (err instanceof UnauthorizedError) {
      return NextResponse.json({ error: err.message }, { status: 401 });
    }
    const message = err instanceof Error ? err.message : String(err);
    return NextResponse.json({ error: message }, { status: 500 });
  }
}
