import { Agent, type AgentEvent, type AgentTool } from '@earendil-works/pi-agent-core';
import { contentText, type AssistantMessage, type Message } from '@earendil-works/pi-ai';
import type { SupabaseClient } from '@supabase/supabase-js';
import { createUserModelRuntime, type ModelProviderConfigInput } from '@/lib/model-provider';
import { ObsBackendClient } from '@/lib/obs-client';
import type { PendingApprovalPayload, ToolRiskLevel } from '@/lib/types';
import {
  getPendingApprovalStore,
  runToolThroughApprovalGraph,
  type ApprovalGraphState,
} from './approval-graph';
import { getSkillRegistry } from './skills/registry';
import {
  ALL_OBS_TOOLS,
  resolveRiskLevel,
  toJsonSchemaParameters,
} from './tools';

export interface ChatTurnMessage {
  role: 'user' | 'assistant';
  content: string;
}

export interface RunObsAgentParams {
  modelConfig: ModelProviderConfigInput;
  obsBackendUrl: string;
  autoApproveLowRisk: boolean;
  customSystemPrompt?: string | null;
  enabledSkillIds?: string[];
  disabledSkillIds?: string[];
  history: ChatTurnMessage[];
  userMessage: string;
  userId: string;
  supabase: SupabaseClient;
  signal?: AbortSignal;
  callbacks?: {
    onTextDelta?: (delta: string) => void;
    onToolStart?: (event: {
      toolCallId: string;
      toolName: string;
      args: Record<string, unknown>;
      riskLevel: ToolRiskLevel;
    }) => void;
    onToolResult?: (event: {
      toolCallId: string;
      toolName: string;
      summary: string;
      data: unknown;
      isError: boolean;
      riskLevel: ToolRiskLevel;
    }) => void;
    onApprovalRequired?: (approval: PendingApprovalPayload) => void;
  };
}

export interface RunObsAgentResult {
  assistantText: string;
  pendingApprovals: PendingApprovalPayload[];
  errorMessage?: string;
}

const BASE_SYSTEM_PROMPT = `你是「OBS Live Overlay Kit」的专属智能操控副驾驶（AI Copilot），服务于正在使用 Java Spring Boot OBS 直播插件（默认 http://localhost:8080）的主播。

## 核心工作原则
1. **真实调用工具，绝不伪造结果**：只要用户表达了查看状态、调整视觉风格/极简模式、控制计时器、编排 PK、管理弹幕过滤/房管、控制网易云音乐或存取云端预设的意图，必须通过已挂载的工具执行。
2. **明确区分低风险与高风险操作**：
   - 低风险工具（查询状态、切换外观/主题、PK 配置、加减秒/设时长/开始暂停、添加单个屏蔽词、调整防刷屏/粉丝牌/礼物联动、音乐设置、保存云端预设）会在开启自动批准时直接执行。
   - 高风险工具（重置/切换计时器模式、清零或停止 PK、批量覆盖或清空屏蔽词、切换或断开直播间弹幕连接、批量覆盖应用云端预设）会自动触发 LangGraph 人工审批中断，向主播展示审批卡片；此时只需简明说明操作正在等待主播确认即可。
3. **简洁、直播间友好**：你嵌在 OBS 窄屏 Dock 中，请用简洁清晰的中文回复，用短列表总结实际生效的参数，不要输出冗长废话。
4. **隐私与安全**：严禁在对话或回复中输出任何 API Key 或 B 站明文 Cookie。`;

export function buildObsAgentSystemPrompt(options: {
  enabledSkillIds?: string[];
  disabledSkillIds?: string[];
  customSystemPrompt?: string | null;
}): string {
  const registry = getSkillRegistry();
  const skillsSection = registry.buildSystemPromptSection({
    enabledSkillIds: options.enabledSkillIds,
    disabledSkillIds: options.disabledSkillIds,
    freshScan: true,
  });

  const sections = [BASE_SYSTEM_PROMPT];
  if (skillsSection) {
    sections.push(skillsSection);
  }
  if (options.customSystemPrompt && options.customSystemPrompt.trim()) {
    sections.push(
      `## 主播自定义风格与人设要求\n${options.customSystemPrompt.trim()}`
    );
  }
  return sections.join('\n\n');
}

function buildPriorPiMessages(
  history: ChatTurnMessage[],
  modelMeta: { api: string; provider: string; id: string }
): Message[] {
  const now = Date.now();
  const result: Message[] = [];
  for (let i = 0; i < history.length; i++) {
    const item = history[i];
    const text = item.content.trim();
    if (!text) continue;
    if (item.role === 'user') {
      result.push({
        role: 'user',
        content: text,
        timestamp: now - (history.length - i) * 1000,
      });
    } else {
      const assistantMsg: AssistantMessage = {
        role: 'assistant',
        content: [{ type: 'text', text }],
        api: modelMeta.api,
        provider: modelMeta.provider,
        model: modelMeta.id,
        usage: {
          input: 0,
          output: 0,
          cacheRead: 0,
          cacheWrite: 0,
          totalTokens: 0,
          cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 },
        },
        stopReason: 'stop',
        timestamp: now - (history.length - i) * 1000,
      };
      result.push(assistantMsg);
    }
  }
  return result;
}

/**
 * Runs a user prompt through the Pi Agent Harness (@earendil-works/pi-agent-core),
 * using @earendil-works/pi-ai for multi-provider streaming and @langchain/langgraph
 * for risk classification + Human-in-the-Loop interrupt() checkpoints.
 */
export async function runObsAgentTurn(
  params: RunObsAgentParams
): Promise<RunObsAgentResult> {
  const runtime = createUserModelRuntime(params.modelConfig);
  const obsClient = new ObsBackendClient({ baseUrl: params.obsBackendUrl });
  const systemPrompt = buildObsAgentSystemPrompt({
    enabledSkillIds: params.enabledSkillIds,
    disabledSkillIds: params.disabledSkillIds,
    customSystemPrompt: params.customSystemPrompt,
  });

  const pendingApprovals: PendingApprovalPayload[] = [];
  const pendingStore = getPendingApprovalStore();

  const piTools: AgentTool<Record<string, unknown>>[] = ALL_OBS_TOOLS.map(
    (toolDef) => ({
      name: toolDef.name,
      label: toolDef.label,
      description: toolDef.description,
      parameters: toJsonSchemaParameters(toolDef.schema),
      executionMode: 'sequential',
      execute: async (toolCallId, rawParams) => {
        const args = (rawParams ?? {}) as Record<string, unknown>;
        const outcome = await runToolThroughApprovalGraph({
          toolCallId,
          toolName: toolDef.name,
          rawArgs: args,
          autoApproveLowRisk: params.autoApproveLowRisk,
          runtime: {
            obsClient,
            userId: params.userId,
            supabase: params.supabase,
          },
        });

        if (outcome.kind === 'interrupted') {
          pendingApprovals.push(outcome.approval);
          pendingStore.set(outcome.threadId, {
            threadId: outcome.threadId,
            userId: params.userId,
            approval: outcome.approval,
            userPrompt: params.userMessage,
            obsBackendUrl: params.obsBackendUrl,
            createdAt: new Date().toISOString(),
          });
          params.callbacks?.onApprovalRequired?.(outcome.approval);

          return {
            content: [
              {
                type: 'text',
                text: JSON.stringify({
                  status: 'awaiting_approval',
                  threadId: outcome.threadId,
                  toolName: outcome.approval.toolName,
                  impactSummary: outcome.approval.impactSummary,
                }),
              },
            ],
            details: {
              status: 'awaiting_approval',
              approval: outcome.approval,
            },
            terminate: true,
          };
        }

        const state = outcome.state;
        const isError = state.status === 'error';
        params.callbacks?.onToolResult?.({
          toolCallId,
          toolName: toolDef.name,
          summary: state.resultSummary,
          data: state.resultData,
          isError,
          riskLevel: state.riskLevel,
        });

        return {
          content: [
            {
              type: 'text',
              text: JSON.stringify(
                {
                  status: state.status,
                  summary: state.resultSummary,
                  data: state.resultData,
                  ...(state.errorMessage ? { error: state.errorMessage } : {}),
                },
                null,
                2
              ),
            },
          ],
          details: {
            status: state.status,
            summary: state.resultSummary,
            riskLevel: state.riskLevel,
            decision: state.decision,
            data: state.resultData,
          },
          isError,
        };
      },
    })
  );

  const priorMessages = buildPriorPiMessages(params.history, {
    api: runtime.model.api,
    provider: runtime.model.provider,
    id: runtime.model.id,
  });
  const agent = new Agent({
    streamFn: runtime.streamFn,
    getApiKey: () => runtime.apiKey,
    toolExecution: 'sequential',
    finishTurn: () => {
      if (pendingApprovals.length > 0) {
        return { action: 'end' };
      }
      return undefined;
    },
    initialState: {
      systemPrompt,
      model: runtime.model,
      tools: piTools,
      thinkingLevel: 'off',
      ...(priorMessages.length > 0 ? { messages: priorMessages } : {}),
    },
  });

  if (params.signal) {
    params.signal.addEventListener('abort', () => agent.abort(), { once: true });
  }

  let accumulatedText = '';

  const unsubscribe = agent.subscribe((event: AgentEvent) => {
    if (event.type === 'message_update') {
      if (event.assistantMessageEvent.type === 'text_delta') {
        const delta = event.assistantMessageEvent.delta;
        if (delta) {
          accumulatedText += delta;
          params.callbacks?.onTextDelta?.(delta);
        }
      }
    } else if (event.type === 'tool_execution_start') {
      const def = ALL_OBS_TOOLS.find((t) => t.name === event.toolName);
      let riskLevel: ToolRiskLevel = 'low';
      if (def) {
        try {
          const parsed = def.schema.safeParse(event.args ?? {});
          riskLevel = parsed.success
            ? resolveRiskLevel(def, parsed.data)
            : typeof def.riskLevel === 'string'
              ? def.riskLevel
              : 'high';
        } catch {
          riskLevel = 'high';
        }
      }
      params.callbacks?.onToolStart?.({
        toolCallId: event.toolCallId,
        toolName: event.toolName,
        args: (event.args ?? {}) as Record<string, unknown>,
        riskLevel,
      });
    }
  });

  try {
    await agent.prompt(params.userMessage);
    await agent.waitForIdle();
  } finally {
    unsubscribe();
  }

  // Fallback if provider emitted final text without streaming deltas
  if (!accumulatedText) {
    const lastAssistant = [...agent.state.messages]
      .reverse()
      .find((m) => m.role === 'assistant');
    if (lastAssistant && lastAssistant.role === 'assistant') {
      accumulatedText = contentText(lastAssistant.content).trim();
    }
  }

  if (pendingApprovals.length > 0 && !accumulatedText.trim()) {
    const first = pendingApprovals[0];
    const notice = `检测到高风险操作「${first.toolName}」（${first.argsSummary}），已暂停并生成审批确认单，请点击下方【批准执行】或【拒绝】。`;
    accumulatedText = notice;
    params.callbacks?.onTextDelta?.(notice);
  }

  return {
    assistantText: accumulatedText,
    pendingApprovals,
    errorMessage: agent.state.errorMessage,
  };
}

/**
 * After LangGraph resumes from interrupt() (approved or rejected), asks Pi Agent
 * to summarize the final OBS execution result cleanly for the streamer.
 */
export async function summarizeApprovalOutcomeWithAgent(params: {
  modelConfig: ModelProviderConfigInput;
  originalPrompt: string;
  finalState: ApprovalGraphState;
}): Promise<string> {
  try {
    const runtime = createUserModelRuntime(params.modelConfig);
    const agent = new Agent({
      streamFn: runtime.streamFn,
      getApiKey: () => runtime.apiKey,
      initialState: {
        systemPrompt:
          '你是 OBS 直播操控副驾驶。高风险审批流已结束，请用 1~3 句简洁中文向主播汇报最终结果，不要虚构未执行的内容。',
        model: runtime.model,
        tools: [],
        thinkingLevel: 'off',
      },
    });

    let summary = '';
    const unsub = agent.subscribe((event) => {
      if (
        event.type === 'message_update' &&
        event.assistantMessageEvent.type === 'text_delta'
      ) {
        summary += event.assistantMessageEvent.delta;
      }
    });

    const reportInput = JSON.stringify(
      {
        originalUserRequest: params.originalPrompt,
        toolName: params.finalState.toolName,
        argsSummary: params.finalState.argsSummary,
        decision: params.finalState.decision,
        status: params.finalState.status,
        resultSummary: params.finalState.resultSummary,
        errorMessage: params.finalState.errorMessage,
      },
      null,
      2
    );

    try {
      await agent.prompt(`请根据以下审批执行结果生成简短汇报：\n${reportInput}`);
      await agent.waitForIdle();
    } finally {
      unsub();
    }

    if (summary.trim()) {
      return summary.trim();
    }
  } catch (err) {
    console.warn('[ObsAgent] Failed to summarize approval outcome via LLM:', err);
  }

  return params.finalState.resultSummary;
}
