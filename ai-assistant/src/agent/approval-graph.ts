import crypto from 'node:crypto';
import type { SupabaseClient } from '@supabase/supabase-js';
import {
  Annotation,
  Command,
  END,
  MemorySaver,
  START,
  StateGraph,
  interrupt,
  type LangGraphRunnableConfig,
} from '@langchain/langgraph';
import type { ObsBackendClient } from '@/lib/obs-client';
import type {
  AuditDecision,
  PendingApprovalPayload,
  ToolRiskLevel,
} from '@/lib/types';
import { inspectObsToolCall, OBS_TOOL_MAP } from './tools';

export interface ApprovalRuntimeDeps {
  obsClient: ObsBackendClient;
  userId: string;
  supabase?: SupabaseClient;
  writeAuditLog?: (entry: {
    userId: string;
    threadId: string;
    toolName: string;
    toolArgs: Record<string, unknown>;
    riskLevel: ToolRiskLevel;
    decision: AuditDecision;
    resultSummary: string;
  }) => Promise<void>;
}

const ApprovalStateAnnotation = Annotation.Root({
  threadId: Annotation<string>({
    reducer: (_, next) => next,
    default: () => '',
  }),
  toolCallId: Annotation<string>({
    reducer: (_, next) => next,
    default: () => '',
  }),
  toolName: Annotation<string>({
    reducer: (_, next) => next,
    default: () => '',
  }),
  rawArgs: Annotation<Record<string, unknown>>({
    reducer: (_, next) => next,
    default: () => ({}),
  }),
  parsedArgs: Annotation<Record<string, unknown>>({
    reducer: (_, next) => next,
    default: () => ({}),
  }),
  auditArgs: Annotation<Record<string, unknown>>({
    reducer: (_, next) => next,
    default: () => ({}),
  }),
  riskLevel: Annotation<ToolRiskLevel>({
    reducer: (_, next) => next,
    default: () => 'high',
  }),
  autoApproveLowRisk: Annotation<boolean>({
    reducer: (_, next) => next,
    default: () => true,
  }),
  argsSummary: Annotation<string>({
    reducer: (_, next) => next,
    default: () => '',
  }),
  impactSummary: Annotation<string>({
    reducer: (_, next) => next,
    default: () => '',
  }),
  approved: Annotation<boolean | null>({
    reducer: (_, next) => next,
    default: () => null,
  }),
  decision: Annotation<AuditDecision | null>({
    reducer: (_, next) => next,
    default: () => null,
  }),
  status: Annotation<'pending' | 'executed' | 'rejected' | 'error'>({
    reducer: (_, next) => next,
    default: () => 'pending',
  }),
  resultData: Annotation<unknown>({
    reducer: (_, next) => next,
    default: () => null,
  }),
  resultSummary: Annotation<string>({
    reducer: (_, next) => next,
    default: () => '',
  }),
  errorMessage: Annotation<string | null>({
    reducer: (_, next) => next,
    default: () => null,
  }),
});

export type ApprovalGraphState = typeof ApprovalStateAnnotation.State;

interface ApprovalConfigurable {
  thread_id?: string;
  runtime?: ApprovalRuntimeDeps;
}

async function persistAuditLog(
  runtime: ApprovalRuntimeDeps | undefined,
  entry: {
    threadId: string;
    toolName: string;
    toolArgs: Record<string, unknown>;
    riskLevel: ToolRiskLevel;
    decision: AuditDecision;
    resultSummary: string;
  }
): Promise<void> {
  if (!runtime) {
    return;
  }

  if (runtime.writeAuditLog) {
    try {
      await runtime.writeAuditLog({
        userId: runtime.userId,
        ...entry,
      });
    } catch (err) {
      console.warn('[ApprovalGraph] Custom audit log writer failed:', err);
    }
    return;
  }

  if (!runtime.supabase || !runtime.userId) {
    return;
  }

  try {
    const { error } = await runtime.supabase.from('agent_audit_logs').insert({
      user_id: runtime.userId,
      thread_id: entry.threadId,
      tool_name: entry.toolName,
      tool_args: entry.toolArgs,
      risk_level: entry.riskLevel,
      decision: entry.decision,
      result_summary: entry.resultSummary,
    });
    if (error) {
      console.warn(
        '[ApprovalGraph] Failed to insert agent_audit_logs (check schema.sql):',
        error.message
      );
    }
  } catch (err) {
    console.warn('[ApprovalGraph] Audit log persistence error:', err);
  }
}

export function createApprovalWorkflow(checkpointer = new MemorySaver()) {
  const graph = new StateGraph(ApprovalStateAnnotation)
    .addNode('classify_tools', (state: ApprovalGraphState) => {
      try {
        const inspection = inspectObsToolCall(state.toolName, state.rawArgs);
        return {
          parsedArgs: inspection.parsedArgs,
          auditArgs: inspection.auditArgs,
          riskLevel: inspection.riskLevel,
          argsSummary: inspection.argsSummary,
          impactSummary: inspection.impactSummary,
          errorMessage: null,
        };
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err);
        return {
          status: 'error' as const,
          errorMessage: message,
          resultSummary: message,
        };
      }
    })
    .addNode('human_approval', (state: ApprovalGraphState) => {
      const approvalPayload: PendingApprovalPayload = {
        approvalId: crypto.randomUUID(),
        threadId: state.threadId,
        toolCallId: state.toolCallId,
        toolName: state.toolName,
        toolArgs: state.auditArgs,
        argsSummary: state.argsSummary,
        riskLevel: state.riskLevel,
        impactSummary: state.impactSummary,
        createdAt: new Date().toISOString(),
      };

      const resumeInput = interrupt<
        PendingApprovalPayload,
        { approved: boolean; note?: string }
      >(approvalPayload);

      const approved = Boolean(resumeInput?.approved);
      return {
        approved,
        decision: approved ? ('approved' as const) : ('rejected' as const),
      };
    })
    .addNode(
      'execute_tools',
      async (
        state: ApprovalGraphState,
        config?: LangGraphRunnableConfig<ApprovalConfigurable>
      ) => {
        const runtime = config?.configurable?.runtime;
        if (!runtime?.obsClient) {
          const msg = '缺少 OBS 后端客户端运行时上下文，无法执行工具。';
          return {
            status: 'error' as const,
            errorMessage: msg,
            resultSummary: msg,
          };
        }

        const tool = OBS_TOOL_MAP.get(state.toolName);
        if (!tool) {
          const msg = `未找到工具定义：${state.toolName}`;
          return {
            status: 'error' as const,
            errorMessage: msg,
            resultSummary: msg,
          };
        }

        const decision: AuditDecision =
          state.decision === 'approved' ? 'approved' : 'auto';

        try {
          const execution = await tool.execute(state.parsedArgs, {
            obsClient: runtime.obsClient,
            userId: runtime.userId,
            supabase: runtime.supabase,
          });

          await persistAuditLog(runtime, {
            threadId: state.threadId,
            toolName: state.toolName,
            toolArgs: state.auditArgs,
            riskLevel: state.riskLevel,
            decision,
            resultSummary: execution.summary,
          });

          return {
            status: 'executed' as const,
            decision,
            resultData: execution.data,
            resultSummary: execution.summary,
            errorMessage: null,
          };
        } catch (err) {
          const msg = err instanceof Error ? err.message : String(err);
          await persistAuditLog(runtime, {
            threadId: state.threadId,
            toolName: state.toolName,
            toolArgs: state.auditArgs,
            riskLevel: state.riskLevel,
            decision,
            resultSummary: `执行失败：${msg}`,
          });

          return {
            status: 'error' as const,
            decision,
            resultData: null,
            resultSummary: `执行失败：${msg}`,
            errorMessage: msg,
          };
        }
      }
    )
    .addNode(
      'reject_tool',
      async (
        state: ApprovalGraphState,
        config?: LangGraphRunnableConfig<ApprovalConfigurable>
      ) => {
        const runtime = config?.configurable?.runtime;
        const summary = `已拒绝执行高风险工具 ${state.toolName}（${state.argsSummary}），操作已安全中止。`;

        await persistAuditLog(runtime, {
          threadId: state.threadId,
          toolName: state.toolName,
          toolArgs: state.auditArgs,
          riskLevel: state.riskLevel,
          decision: 'rejected',
          resultSummary: summary,
        });

        return {
          status: 'rejected' as const,
          decision: 'rejected' as const,
          resultData: null,
          resultSummary: summary,
          errorMessage: null,
        };
      }
    )
    .addEdge(START, 'classify_tools')
    .addConditionalEdges('classify_tools', (state: ApprovalGraphState) => {
      if (state.status === 'error' || state.errorMessage) {
        return END;
      }
      if (state.riskLevel === 'low' && state.autoApproveLowRisk) {
        return 'execute_tools';
      }
      return 'human_approval';
    })
    .addConditionalEdges('human_approval', (state: ApprovalGraphState) => {
      return state.approved ? 'execute_tools' : 'reject_tool';
    })
    .addEdge('execute_tools', END)
    .addEdge('reject_tool', END);

  const compiled = graph.compile({ checkpointer });
  return { graph: compiled, checkpointer };
}

export type CompiledApprovalGraph = ReturnType<
  typeof createApprovalWorkflow
>['graph'];

export interface RunApprovalInput {
  threadId?: string;
  toolCallId: string;
  toolName: string;
  rawArgs: Record<string, unknown>;
  autoApproveLowRisk: boolean;
  runtime: ApprovalRuntimeDeps;
  workflow?: CompiledApprovalGraph;
}

export type ApprovalRunOutcome =
  | {
      kind: 'interrupted';
      threadId: string;
      approval: PendingApprovalPayload;
    }
  | {
      kind: 'completed';
      threadId: string;
      state: ApprovalGraphState;
    };

export interface StoredPendingApproval {
  threadId: string;
  userId: string;
  approval: PendingApprovalPayload;
  userPrompt: string;
  obsBackendUrl: string;
  createdAt: string;
}

const globalForApproval = globalThis as typeof globalThis & {
  __obsApprovalWorkflow?: ReturnType<typeof createApprovalWorkflow>;
  __obsPendingApprovals?: Map<string, StoredPendingApproval>;
};

export function getSharedApprovalWorkflow() {
  if (!globalForApproval.__obsApprovalWorkflow) {
    globalForApproval.__obsApprovalWorkflow = createApprovalWorkflow(
      new MemorySaver()
    );
  }
  return globalForApproval.__obsApprovalWorkflow;
}

export function getPendingApprovalStore(): Map<string, StoredPendingApproval> {
  if (!globalForApproval.__obsPendingApprovals) {
    globalForApproval.__obsPendingApprovals = new Map();
  }
  return globalForApproval.__obsPendingApprovals;
}

function extractInterruptPayload(
  rawResult: unknown
): PendingApprovalPayload | null {
  if (!rawResult || typeof rawResult !== 'object') {
    return null;
  }
  const interrupts = (
    rawResult as { __interrupt__?: Array<{ value?: unknown }> }
  ).__interrupt__;
  if (Array.isArray(interrupts) && interrupts.length > 0) {
    const first = interrupts[0];
    if (first && first.value && typeof first.value === 'object') {
      return first.value as PendingApprovalPayload;
    }
  }
  return null;
}

/**
 * Runs a single tool invocation through the LangGraph risk-classification & approval workflow.
 * Low-risk tools (when autoApproveLowRisk is true) auto-execute; high-risk tools trigger
 * LangGraph interrupt() and persist a checkpoint in MemorySaver.
 */
export async function runToolThroughApprovalGraph(
  params: RunApprovalInput
): Promise<ApprovalRunOutcome> {
  const threadId = params.threadId || `obs-approval-${crypto.randomUUID()}`;
  const workflow = params.workflow ?? getSharedApprovalWorkflow().graph;

  const rawResult = await workflow.invoke(
    {
      threadId,
      toolCallId: params.toolCallId,
      toolName: params.toolName,
      rawArgs: params.rawArgs ?? {},
      autoApproveLowRisk: params.autoApproveLowRisk,
    },
    {
      configurable: {
        thread_id: threadId,
        runtime: params.runtime,
      },
    }
  );

  const interruptPayload = extractInterruptPayload(rawResult);
  if (interruptPayload) {
    return {
      kind: 'interrupted',
      threadId,
      approval: interruptPayload,
    };
  }

  return {
    kind: 'completed',
    threadId,
    state: rawResult as ApprovalGraphState,
  };
}

/**
 * Resumes an interrupted LangGraph thread using Command({ resume: { approved } }).
 */
export async function resumeToolApprovalGraph(params: {
  threadId: string;
  approved: boolean;
  note?: string;
  runtime: ApprovalRuntimeDeps;
  workflow?: CompiledApprovalGraph;
}): Promise<ApprovalGraphState> {
  const workflow = params.workflow ?? getSharedApprovalWorkflow().graph;

  const result = await workflow.invoke(
    new Command({
      resume: {
        approved: params.approved,
        note: params.note,
      },
    }),
    {
      configurable: {
        thread_id: params.threadId,
        runtime: params.runtime,
      },
    }
  );

  return result as ApprovalGraphState;
}
