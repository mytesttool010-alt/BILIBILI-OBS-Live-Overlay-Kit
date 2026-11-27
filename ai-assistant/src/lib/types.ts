export type ModelProviderKind =
  | 'openai'
  | 'anthropic'
  | 'google'
  | 'openai-compatible';

export type ToolRiskLevel = 'low' | 'high';

export type AuditDecision = 'auto' | 'approved' | 'rejected';

export interface UserAiConfigRecord {
  user_id: string;
  provider: ModelProviderKind;
  base_url: string | null;
  model_id: string;
  api_key_encrypted: string | null;
  api_key_hint: string | null;
  obs_backend_url: string;
  auto_approve_low_risk: boolean;
  custom_system_prompt: string | null;
  updated_at: string;
}

export interface UserAiConfigPublic {
  provider: ModelProviderKind;
  baseUrl: string;
  modelId: string;
  hasApiKey: boolean;
  apiKeyHint: string;
  obsBackendUrl: string;
  autoApproveLowRisk: boolean;
  customSystemPrompt: string;
  updatedAt?: string;
}

export interface UserObsPresetRecord {
  id: string;
  user_id: string;
  preset_name: string;
  description: string | null;
  config_snapshot: ObsConfigSnapshot;
  created_at: string;
  updated_at: string;
}

export interface AgentAuditLogRecord {
  id: string;
  user_id: string;
  thread_id: string;
  tool_name: string;
  tool_args: Record<string, unknown>;
  risk_level: ToolRiskLevel;
  decision: AuditDecision;
  result_summary: string | null;
  created_at: string;
}

export interface ObsConfigSnapshot {
  capturedAt: string;
  overlay?: Record<string, unknown>;
  timer?: Record<string, unknown>;
  pk?: Record<string, unknown>;
  danmaku?: Record<string, unknown>;
  music?: Record<string, unknown>;
}

export interface PendingApprovalPayload {
  approvalId: string;
  threadId: string;
  toolCallId: string;
  toolName: string;
  toolArgs: Record<string, unknown>;
  argsSummary: string;
  riskLevel: ToolRiskLevel;
  impactSummary: string;
  createdAt: string;
}

export interface ToolExecutionEvent {
  toolCallId: string;
  toolName: string;
  toolArgs: Record<string, unknown>;
  riskLevel: ToolRiskLevel;
  status: 'running' | 'completed' | 'awaiting_approval' | 'rejected' | 'error';
  result?: unknown;
  resultSummary?: string;
  approval?: PendingApprovalPayload;
}

export interface SkillDefinition {
  id: string;
  name: string;
  description: string;
  triggers: string[];
  recommendedTools: string[];
  instructions: string;
  filePath: string;
  loadedAt: string;
}
