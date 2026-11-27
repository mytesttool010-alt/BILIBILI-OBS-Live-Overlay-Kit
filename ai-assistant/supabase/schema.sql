-- ============================================================================
-- OBS Live Overlay Kit — AI Assistant Supabase Schema & Strict RLS Policies
-- ============================================================================
-- 使用方法：
-- 1. 打开 Supabase Dashboard -> SQL Editor -> New Query
-- 2. 全选复制本文件并点击 Run 执行
-- 3. 所有表均强制开启 RLS（Row Level Security），严格校验 auth.uid() = user_id，
--    服务端 Next.js API Route 仅使用登录用户的 JWT，不依赖 service_role Key。
-- ============================================================================

create extension if not exists pgcrypto;

-- 通用 updated_at 自动更新触发器函数
create or replace function public.set_updated_at()
returns trigger
language plpgsql
as $$
begin
  new.updated_at = now();
  return new;
end;
$$;

-- ============================================================================
-- 1. public.user_ai_configs：用户个人模型提供商与 AI 助手偏好配置
-- ============================================================================
create table if not exists public.user_ai_configs (
  user_id uuid primary key references auth.users(id) on delete cascade,
  provider text not null default 'openai'
    check (provider in ('openai', 'anthropic', 'google', 'openai-compatible')),
  base_url text,
  model_id text not null default 'gpt-4o-mini',
  api_key_encrypted text,
  api_key_hint text,
  obs_backend_url text not null default 'http://localhost:8080',
  auto_approve_low_risk boolean not null default true,
  custom_system_prompt text,
  updated_at timestamptz not null default now()
);

drop trigger if exists trg_user_ai_configs_updated_at on public.user_ai_configs;
create trigger trg_user_ai_configs_updated_at
  before update on public.user_ai_configs
  for each row
  execute function public.set_updated_at();

alter table public.user_ai_configs enable row level security;

drop policy if exists "user_ai_configs_select_own" on public.user_ai_configs;
create policy "user_ai_configs_select_own"
  on public.user_ai_configs for select
  using (auth.uid() = user_id);

drop policy if exists "user_ai_configs_insert_own" on public.user_ai_configs;
create policy "user_ai_configs_insert_own"
  on public.user_ai_configs for insert
  with check (auth.uid() = user_id);

drop policy if exists "user_ai_configs_update_own" on public.user_ai_configs;
create policy "user_ai_configs_update_own"
  on public.user_ai_configs for update
  using (auth.uid() = user_id)
  with check (auth.uid() = user_id);

drop policy if exists "user_ai_configs_delete_own" on public.user_ai_configs;
create policy "user_ai_configs_delete_own"
  on public.user_ai_configs for delete
  using (auth.uid() = user_id);

-- ============================================================================
-- 2. public.user_obs_presets：用户云端 OBS 整套配置预设（不含敏感 Cookie）
-- ============================================================================
create table if not exists public.user_obs_presets (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete cascade,
  preset_name text not null check (char_length(trim(preset_name)) > 0),
  description text,
  config_snapshot jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (user_id, preset_name)
);

create index if not exists idx_user_obs_presets_user_updated
  on public.user_obs_presets (user_id, updated_at desc);

drop trigger if exists trg_user_obs_presets_updated_at on public.user_obs_presets;
create trigger trg_user_obs_presets_updated_at
  before update on public.user_obs_presets
  for each row
  execute function public.set_updated_at();

alter table public.user_obs_presets enable row level security;

drop policy if exists "user_obs_presets_select_own" on public.user_obs_presets;
create policy "user_obs_presets_select_own"
  on public.user_obs_presets for select
  using (auth.uid() = user_id);

drop policy if exists "user_obs_presets_insert_own" on public.user_obs_presets;
create policy "user_obs_presets_insert_own"
  on public.user_obs_presets for insert
  with check (auth.uid() = user_id);

drop policy if exists "user_obs_presets_update_own" on public.user_obs_presets;
create policy "user_obs_presets_update_own"
  on public.user_obs_presets for update
  using (auth.uid() = user_id)
  with check (auth.uid() = user_id);

drop policy if exists "user_obs_presets_delete_own" on public.user_obs_presets;
create policy "user_obs_presets_delete_own"
  on public.user_obs_presets for delete
  using (auth.uid() = user_id);

-- ============================================================================
-- 3. public.agent_audit_logs：AI 助手自动执行与人工审批审计日志
-- ============================================================================
create table if not exists public.agent_audit_logs (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete cascade,
  thread_id text not null,
  tool_name text not null,
  tool_args jsonb not null default '{}'::jsonb,
  risk_level text not null check (risk_level in ('low', 'high')),
  decision text not null check (decision in ('auto', 'approved', 'rejected')),
  result_summary text,
  created_at timestamptz not null default now()
);

create index if not exists idx_agent_audit_logs_user_created
  on public.agent_audit_logs (user_id, created_at desc);

alter table public.agent_audit_logs enable row level security;

drop policy if exists "agent_audit_logs_select_own" on public.agent_audit_logs;
create policy "agent_audit_logs_select_own"
  on public.agent_audit_logs for select
  using (auth.uid() = user_id);

drop policy if exists "agent_audit_logs_insert_own" on public.agent_audit_logs;
create policy "agent_audit_logs_insert_own"
  on public.agent_audit_logs for insert
  with check (auth.uid() = user_id);

drop policy if exists "agent_audit_logs_delete_own" on public.agent_audit_logs;
create policy "agent_audit_logs_delete_own"
  on public.agent_audit_logs for delete
  using (auth.uid() = user_id);

-- ============================================================================
-- 4. 授予已登录角色（authenticated）表级权限（PostgreSQL 先校验 GRANT 再校验 RLS）
-- ============================================================================
grant usage on schema public to authenticated;

grant select, insert, update, delete on table public.user_ai_configs to authenticated;
grant select, insert, update, delete on table public.user_obs_presets to authenticated;
grant select, insert, delete on table public.agent_audit_logs to authenticated;

notify pgrst, 'reload schema';
