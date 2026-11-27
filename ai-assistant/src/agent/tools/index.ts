import {
  danmakuConfigureFiltersAndLinkageTool,
  danmakuConnectionTool,
  danmakuManageBlockedWordsTool,
  danmakuSendMockTool,
  musicConfigureTool,
} from './danmaku-music-tools';
import {
  obsGetAllStatusTool,
  obsScanPkAssetsTool,
  overlayUpdateVisualTool,
} from './overlay-tools';
import { presetApplyTool, presetSaveCurrentTool } from './preset-tools';
import {
  pkConfigureTool,
  pkResetOrStopTool,
  pkSimulateStateTool,
  timerControlTool,
} from './timer-pk-tools';
import {
  resolveRiskLevel,
  toJsonSchemaParameters,
  type ObsToolDefinition,
  type ObsToolExecutionContext,
  type ObsToolExecutionResult,
} from './types';
import type { ToolRiskLevel } from '@/lib/types';

export * from './types';
export * from './overlay-tools';
export * from './timer-pk-tools';
export * from './danmaku-music-tools';
export * from './preset-tools';

export const ALL_OBS_TOOLS: ObsToolDefinition[] = [
  obsGetAllStatusTool,
  obsScanPkAssetsTool,
  overlayUpdateVisualTool,
  timerControlTool,
  pkConfigureTool,
  pkSimulateStateTool,
  pkResetOrStopTool,
  danmakuManageBlockedWordsTool,
  danmakuConfigureFiltersAndLinkageTool,
  danmakuConnectionTool,
  danmakuSendMockTool,
  musicConfigureTool,
  presetSaveCurrentTool,
  presetApplyTool,
];

export const OBS_TOOL_MAP = new Map<string, ObsToolDefinition>(
  ALL_OBS_TOOLS.map((tool) => [tool.name, tool])
);

export interface ValidatedToolInspection {
  tool: ObsToolDefinition;
  parsedArgs: Record<string, unknown>;
  riskLevel: ToolRiskLevel;
  impactSummary: string;
  argsSummary: string;
  auditArgs: Record<string, unknown>;
}

/**
 * Validates raw tool arguments against the tool's Zod schema and computes
 * risk classification, human-readable impact description, and sanitized audit args.
 */
export function inspectObsToolCall(
  toolName: string,
  rawArgs: unknown
): ValidatedToolInspection {
  const tool = OBS_TOOL_MAP.get(toolName);
  if (!tool) {
    throw new Error(`Unknown OBS tool: ${toolName}`);
  }

  const parsed = tool.schema.safeParse(rawArgs ?? {});
  if (!parsed.success) {
    const detail = parsed.error.issues
      .map((i) => `${i.path.join('.') || '(root)'}: ${i.message}`)
      .join('; ');
    throw new Error(`工具 ${toolName} 参数校验失败：${detail}`);
  }

  const parsedArgs = (parsed.data ?? {}) as Record<string, unknown>;
  const riskLevel = resolveRiskLevel(tool, parsed.data);
  const impactSummary = tool.describeImpact(parsed.data);
  const argsSummary = tool.summarizeArgs
    ? tool.summarizeArgs(parsed.data)
    : JSON.stringify(parsedArgs);
  const auditArgs = tool.sanitizeArgsForAudit
    ? tool.sanitizeArgsForAudit(parsed.data)
    : parsedArgs;

  return {
    tool,
    parsedArgs,
    riskLevel,
    impactSummary,
    argsSummary,
    auditArgs,
  };
}

export async function executeObsToolDirect(
  toolName: string,
  rawArgs: unknown,
  ctx: ObsToolExecutionContext
): Promise<{
  inspection: ValidatedToolInspection;
  result: ObsToolExecutionResult;
}> {
  const inspection = inspectObsToolCall(toolName, rawArgs);
  const result = await inspection.tool.execute(inspection.parsedArgs, ctx);
  return { inspection, result };
}

export { toJsonSchemaParameters };
