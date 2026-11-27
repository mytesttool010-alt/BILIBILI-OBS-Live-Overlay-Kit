import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { parseSkillMarkdown, SkillRegistry } from '@/agent/skills/registry';

const tempDirs: string[] = [];

afterEach(() => {
  for (const dir of tempDirs.splice(0)) {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

describe('SkillRegistry: dynamic scanning & SKILL.md YAML frontmatter parsing', () => {
  it('loads all 3 prebuilt skills from ai-assistant/skills/', () => {
    const registry = new SkillRegistry(path.resolve(process.cwd(), 'skills'));
    const skills = registry.getAll();
    const ids = skills.map((s) => s.id);

    expect(ids).toEqual([
      'danmaku-moderator',
      'obs-theme-stylist',
      'pk-host-director',
    ]);

    const pkSkill = skills.find((s) => s.id === 'pk-host-director')!;
    expect(pkSkill.name).toBe('pk-host-director');
    expect(pkSkill.description).toContain('PK');
    expect(pkSkill.triggers.length).toBeGreaterThan(0);
    expect(pkSkill.recommendedTools).toContain('pk_configure');
    expect(pkSkill.recommendedTools).toContain('timer_control');
    expect(pkSkill.instructions).toContain('pk_configure');
  });

  it('parses YAML frontmatter and body markdown accurately', () => {
    const doc = parseSkillMarkdown(
      `---
name: custom-night-mode
description: 深夜静音与极简播报模式
triggers:
  - 深夜模式
  - 静音
recommendedTools:
  - overlay_update_visual
  - timer_control
---

# 深夜模式指令
请切换到 minimal 极简模式并关闭 timerSound。`,
      'fallback-id'
    );

    expect(doc.frontmatter.name).toBe('custom-night-mode');
    expect(doc.frontmatter.description).toBe('深夜静音与极简播报模式');
    expect(doc.frontmatter.triggers).toEqual(['深夜模式', '静音']);
    expect(doc.frontmatter.recommendedTools).toEqual([
      'overlay_update_visual',
      'timer_control',
    ]);
    expect(doc.instructions).toContain('关闭 timerSound');
  });

  it('hot-reloads newly added skills via rescan() and supports enable/disable filtering', () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'obs-skills-test-'));
    tempDirs.push(tmpDir);

    const skillADir = path.join(tmpDir, 'skill-alpha');
    fs.mkdirSync(skillADir, { recursive: true });
    fs.writeFileSync(
      path.join(skillADir, 'SKILL.md'),
      `---\nname: skill-alpha\ndescription: Alpha skill\ntriggers: [alpha]\nrecommendedTools: [obs_get_all_status]\n---\nAlpha body`,
      'utf8'
    );

    const registry = new SkillRegistry(tmpDir);
    expect(registry.getAll().map((s) => s.id)).toEqual(['skill-alpha']);

    // Dynamically add a second skill on disk and rescan
    const skillBDir = path.join(tmpDir, 'skill-beta');
    fs.mkdirSync(skillBDir, { recursive: true });
    fs.writeFileSync(
      path.join(skillBDir, 'SKILL.md'),
      `---\nname: skill-beta\ndescription: Beta skill\ntriggers: [beta]\nrecommendedTools: [music_configure]\n---\nBeta body`,
      'utf8'
    );

    const rescanned = registry.rescan();
    expect(rescanned.map((s) => s.id)).toEqual(['skill-alpha', 'skill-beta']);

    const promptWithoutAlpha = registry.buildSystemPromptSection({
      disabledSkillIds: ['skill-alpha'],
    });
    expect(promptWithoutAlpha).not.toContain('Alpha body');
    expect(promptWithoutAlpha).toContain('Beta body');
  });
});
