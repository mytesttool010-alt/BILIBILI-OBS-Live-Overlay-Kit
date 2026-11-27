import { NextResponse } from 'next/server';
import { getSkillRegistry } from '@/agent/skills/registry';

export const runtime = 'nodejs';
export const dynamic = 'force-dynamic';

export async function GET() {
  const registry = getSkillRegistry();
  return NextResponse.json({
    skills: registry.getAll(),
    meta: registry.getMetadata(),
  });
}
