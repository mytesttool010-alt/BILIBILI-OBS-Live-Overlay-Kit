import type { SupabaseClient } from '@supabase/supabase-js';
import { z } from 'zod';
import type { ObsBackendClient } from '@/lib/obs-client';
import type { ToolRiskLevel } from '@/lib/types';

export interface ObsToolExecutionContext {
  obsClient: ObsBackendClient;
  userId: string;
  supabase?: SupabaseClient;
}

export interface ObsToolExecutionResult {
  summary: string;
  data: unknown;
}

export interface ObsToolDefinition<TSchema extends z.ZodTypeAny = z.ZodTypeAny> {
  name: string;
  label: string;
  description: string;
  schema: TSchema;
  riskLevel: ToolRiskLevel | ((input: z.infer<TSchema>) => ToolRiskLevel);
  describeImpact: (input: z.infer<TSchema>) => string;
  summarizeArgs?: (input: z.infer<TSchema>) => string;
  sanitizeArgsForAudit?: (input: z.infer<TSchema>) => Record<string, unknown>;
  execute: (
    input: z.infer<TSchema>,
    ctx: ObsToolExecutionContext
  ) => Promise<ObsToolExecutionResult>;
}

export function defineObsTool<TSchema extends z.ZodTypeAny>(
  def: ObsToolDefinition<TSchema>
): ObsToolDefinition<TSchema> {
  return def;
}

export function resolveRiskLevel<TSchema extends z.ZodTypeAny>(
  tool: ObsToolDefinition<TSchema>,
  parsedInput: z.infer<TSchema>
): ToolRiskLevel {
  return typeof tool.riskLevel === 'function'
    ? tool.riskLevel(parsedInput)
    : tool.riskLevel;
}

function sanitizeJsonSchemaNode(node: unknown): unknown {
  if (Array.isArray(node)) {
    return node.map((item) => sanitizeJsonSchemaNode(item));
  }
  if (!node || typeof node !== 'object') {
    return node;
  }

  const record = node as Record<string, unknown>;
  const out: Record<string, unknown> = {};

  for (const [key, value] of Object.entries(record)) {
    // Gemini / OpenAI / Anthropic tool validators reject $schema and propertyNames
    if (key === '$schema' || key === 'propertyNames') {
      continue;
    }
    if (key === 'properties' && value && typeof value === 'object' && !Array.isArray(value)) {
      const sanitizedProps: Record<string, unknown> = {};
      for (const [propKey, propSchema] of Object.entries(value as Record<string, unknown>)) {
        sanitizedProps[propKey] = sanitizeJsonSchemaNode(propSchema);
      }
      out.properties = sanitizedProps;
    } else {
      out[key] = sanitizeJsonSchemaNode(value);
    }
  }

  // Gemini strictly rejects `required` keys that are not declared inside `properties`
  if (Array.isArray(out.required)) {
    const declaredProps =
      out.properties && typeof out.properties === 'object' && !Array.isArray(out.properties)
        ? new Set(Object.keys(out.properties as Record<string, unknown>))
        : new Set<string>();
    const validRequired = out.required.filter(
      (k): k is string => typeof k === 'string' && declaredProps.has(k)
    );
    if (validRequired.length > 0) {
      out.required = validRequired;
    } else {
      delete out.required;
    }
  }

  return out;
}

export function toJsonSchemaParameters(schema: z.ZodTypeAny): Record<string, unknown> {
  const raw = z.toJSONSchema(schema, { target: 'draft-7' }) as Record<string, unknown>;
  return sanitizeJsonSchemaNode(raw) as Record<string, unknown>;
}
