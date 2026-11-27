import fs from 'node:fs';
import path from 'node:path';
import yaml from 'js-yaml';
import type { SkillDefinition } from '@/lib/types';

interface SkillFrontmatter {
  name?: unknown;
  description?: unknown;
  triggers?: unknown;
  recommendedTools?: unknown;
}

export interface ParsedSkillDocument {
  frontmatter: {
    name: string;
    description: string;
    triggers: string[];
    recommendedTools: string[];
  };
  instructions: string;
}

function toStringArray(value: unknown): string[] {
  if (Array.isArray(value)) {
    return value
      .map((v) => (v == null ? '' : String(v).trim()))
      .filter(Boolean);
  }
  if (typeof value === 'string' && value.trim()) {
    return value
      .split(/[,，\n]/)
      .map((s) => s.trim())
      .filter(Boolean);
  }
  return [];
}

/**
 * Parses a SKILL.md document containing YAML frontmatter delimited by --- lines
 * followed by markdown instructions.
 */
export function parseSkillMarkdown(
  rawContent: string,
  fallbackId: string
): ParsedSkillDocument {
  const normalized = rawContent.replace(/^\uFEFF/, '').replace(/\r\n/g, '\n');
  const match = /^---\n([\s\S]*?)\n---\n?([\s\S]*)$/.exec(normalized);

  if (!match) {
    return {
      frontmatter: {
        name: fallbackId,
        description: '',
        triggers: [],
        recommendedTools: [],
      },
      instructions: normalized.trim(),
    };
  }

  const [, rawYaml, rawBody] = match;
  const loaded = (yaml.load(rawYaml) || {}) as SkillFrontmatter;

  const name =
    typeof loaded.name === 'string' && loaded.name.trim()
      ? loaded.name.trim()
      : fallbackId;
  const description =
    typeof loaded.description === 'string' ? loaded.description.trim() : '';
  const triggers = toStringArray(loaded.triggers);
  const recommendedTools = toStringArray(loaded.recommendedTools);

  return {
    frontmatter: {
      name,
      description,
      triggers,
      recommendedTools,
    },
    instructions: rawBody.trim(),
  };
}

export class SkillRegistry {
  readonly skillsDir: string;
  private skills: SkillDefinition[] = [];
  private lastScannedAt: string | null = null;
  private scanErrors: string[] = [];

  constructor(skillsDir?: string) {
    this.skillsDir = skillsDir ?? path.resolve(process.cwd(), 'skills');
    this.rescan();
  }

  /**
   * Synchronously scans <skillsDir>/<skill-name>/SKILL.md and refreshes the registry.
   */
  rescan(): SkillDefinition[] {
    const found: SkillDefinition[] = [];
    const errors: string[] = [];
    const scannedAt = new Date().toISOString();

    if (!fs.existsSync(this.skillsDir)) {
      this.skills = [];
      this.scanErrors = [`Skills directory does not exist: ${this.skillsDir}`];
      this.lastScannedAt = scannedAt;
      return [];
    }

    let entries: fs.Dirent[];
    try {
      entries = fs.readdirSync(this.skillsDir, { withFileTypes: true });
    } catch (err) {
      this.skills = [];
      this.scanErrors = [
        `Failed to read skills directory: ${err instanceof Error ? err.message : String(err)}`,
      ];
      this.lastScannedAt = scannedAt;
      return [];
    }

    for (const entry of entries) {
      if (!entry.isDirectory()) {
        continue;
      }
      const skillId = entry.name;
      const skillFile = path.join(this.skillsDir, skillId, 'SKILL.md');
      if (!fs.existsSync(skillFile)) {
        continue;
      }

      try {
        const content = fs.readFileSync(skillFile, 'utf8');
        const parsed = parseSkillMarkdown(content, skillId);
        found.push({
          id: skillId,
          name: parsed.frontmatter.name,
          description: parsed.frontmatter.description,
          triggers: parsed.frontmatter.triggers,
          recommendedTools: parsed.frontmatter.recommendedTools,
          instructions: parsed.instructions,
          filePath: skillFile,
          loadedAt: scannedAt,
        });
      } catch (err) {
        errors.push(
          `Failed to parse ${skillFile}: ${err instanceof Error ? err.message : String(err)}`
        );
      }
    }

    found.sort((a, b) => a.id.localeCompare(b.id));
    this.skills = found;
    this.scanErrors = errors;
    this.lastScannedAt = scannedAt;
    return this.getAll();
  }

  getAll(): SkillDefinition[] {
    return this.skills.map((s) => ({
      ...s,
      triggers: [...s.triggers],
      recommendedTools: [...s.recommendedTools],
    }));
  }

  getMetadata() {
    return {
      skillsDir: this.skillsDir,
      lastScannedAt: this.lastScannedAt,
      errors: [...this.scanErrors],
      count: this.skills.length,
    };
  }

  /**
   * Filters skills by an optional list of disabled IDs (or explicit enabled IDs).
   */
  getActiveSkills(options?: {
    enabledSkillIds?: string[];
    disabledSkillIds?: string[];
  }): SkillDefinition[] {
    const all = this.getAll();
    if (options?.enabledSkillIds) {
      const allowed = new Set(options.enabledSkillIds);
      return all.filter((s) => allowed.has(s.id) || allowed.has(s.name));
    }
    if (options?.disabledSkillIds && options.disabledSkillIds.length > 0) {
      const blocked = new Set(options.disabledSkillIds);
      return all.filter((s) => !blocked.has(s.id) && !blocked.has(s.name));
    }
    return all;
  }

  /**
   * Renders active skills into a structured system-prompt section for Pi Agent.
   */
  buildSystemPromptSection(options?: {
    enabledSkillIds?: string[];
    disabledSkillIds?: string[];
    freshScan?: boolean;
  }): string {
    if (options?.freshScan) {
      this.rescan();
    }
    const active = this.getActiveSkills(options);
    if (active.length === 0) {
      return '';
    }

    const blocks = active.map((skill) => {
      const triggersText =
        skill.triggers.length > 0 ? skill.triggers.join('、') : '按语义匹配';
      const toolsText =
        skill.recommendedTools.length > 0
          ? skill.recommendedTools.join(', ')
          : '全部可用工具';
      return [
        `### Skill: ${skill.name} (id: ${skill.id})`,
        `- 说明：${skill.description || '无'}`,
        `- 典型触发词：${triggersText}`,
        `- 推荐工具：${toolsText}`,
        '',
        skill.instructions,
      ].join('\n');
    });

    return [
      '## 已挂载动态扩展技能（Dynamic Skills）',
      '以下技能从 `ai-assistant/skills/*/SKILL.md` 动态加载，请在识别到匹配意图时优先遵循其中编排流程：',
      '',
      ...blocks,
    ].join('\n\n');
  }
}

const globalForSkills = globalThis as typeof globalThis & {
  __obsSkillRegistry?: SkillRegistry;
};

export function getSkillRegistry(): SkillRegistry {
  if (!globalForSkills.__obsSkillRegistry) {
    globalForSkills.__obsSkillRegistry = new SkillRegistry();
  }
  return globalForSkills.__obsSkillRegistry;
}
