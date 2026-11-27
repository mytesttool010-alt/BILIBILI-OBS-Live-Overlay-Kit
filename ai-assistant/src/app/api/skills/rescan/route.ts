import { NextResponse } from 'next/server';
import { getSkillRegistry } from '@/agent/skills/registry';

export const runtime = 'nodejs';
export const dynamic = 'force-dynamic';

export async function POST() {
  const registry = getSkillRegistry();
  const skills = registry.rescan();
  return NextResponse.json({
    ok: true,
    skills,
    meta: registry.getMetadata(),
  });
}
