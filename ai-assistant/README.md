# OBS Live Overlay Kit — AI 智能操控副驾驶 (`ai-assistant/`)

`ai-assistant` 是 `obs-live-overlay-kit` 的独立 TypeScript 全栈 AI 副驾驶子项目（默认运行于 `http://localhost:3001`），作为现有 Java Spring Boot OBS 后端（`http://localhost:8080`）的自然语言操控层：主播用一句话即可调整视觉主题、编排互动 PK、控制计时器、配置房管防刷屏规则、管理网易云音乐与备份云端预设。

---

## 核心技术栈架构

| 层级 | 采用方案 | 职责 |
| :--- | :--- | :--- |
| **Agent Harness** | `@earendil-works/pi-agent-core` | Agent 状态机、消息上下文管理、Tool Calling 循环与 `agent.subscribe(...)` 事件流 |
| **Model Provider** | `@earendil-works/pi-ai` | 按登录用户的个人配置动态路由 OpenAI / Anthropic / Google Gemini / 任意 OpenAI-Compatible（DeepSeek、硅基流动、OneAPI、本地 Ollama） |
| **Workflow & HITL 审批** | `@langchain/langgraph` | `classify_tools` 风险分级 → 低风险直通 `execute_tools`；高风险触发 `interrupt()` + `MemorySaver` 暂停，前端确认后以 `new Command({ resume: { approved } })` 恢复或安全中止 |
| **全栈框架 & 流式对话** | Next.js (App Router + TS) + `ai` / `@ai-sdk/react` | UI Message Stream / SSE 实时打字机输出、折叠 Tool Call 卡片、LangGraph 审批卡片与 `useChat` 状态管理 |
| **用户认证 & 持久化** | `@supabase/supabase-js` | 邮箱注册/登录、个人 AES-256-GCM 加密 API Key、云端 OBS 配置预设、AI 操控审计日志；服务端严格透传用户 JWT 依赖 Postgres RLS，不使用 `service_role` Key |
| **动态技能扩展** | `ai-assistant/skills/*/SKILL.md` | 动态热扫描 YAML frontmatter + Markdown 指令，支持 UI 一键开关与「重新扫描 Skills」热加载 |

---

## 第一步：在 Supabase 导入数据库与 RLS 策略

1. 登录 [Supabase Dashboard](https://supabase.com/dashboard) 并进入项目 `https://hcwqdelmtbysqexbcavh.supabase.co`。
2. 点击左侧菜单 **SQL Editor** → **New Query**。
3. 打开本目录的 [supabase/schema.sql](./supabase/schema.sql)，全选复制内容并粘贴到 SQL Editor。
4. 点击 **Run** 执行，确认创建以下 3 张表并已全部开启 **Row Level Security (RLS)**：
   - `public.user_ai_configs`（用户个人模型提供商、加密 API Key、脱敏后缀、OBS 地址、低风险自动批准开关）
   - `public.user_obs_presets`（用户云端 OBS 整套配置快照，自动剔除敏感 B 站 Cookie）
   - `public.agent_audit_logs`（AI 助手每次自动执行与人工审批的完整审计记录）
5. *(可选)* 如希望在本地开发阶段注册后无需等待邮箱验证即可直接登录，可在 Supabase Dashboard → **Authentication** → **Providers** → **Email** 中按需调整 **Confirm email** 开关；若保持开启，前端已内置完整的邮箱验证引导提示。

---

## 第二步：配置环境变量

`ai-assistant/.env.local` 已预置 Supabase 项目地址、Publishable Key、默认 `OBS_BACKEND_URL` 以及随机生成的 32 字节 `CONFIG_ENCRYPTION_SECRET`。如需从模板重新配置：

```bash
cd ai-assistant
cp .env.example .env.local
```

环境变量说明（见 [.env.example](./.env.example)）：

| 变量名 | 说明 |
| :--- | :--- |
| `NEXT_PUBLIC_SUPABASE_URL` | Supabase Project URL（`https://hcwqdelmtbysqexbcavh.supabase.co`） |
| `NEXT_PUBLIC_SUPABASE_PUBLISHABLE_KEY` | Supabase Publishable Key（仅前端和用户 JWT RLS 使用，严禁放 `service_role`） |
| `OBS_BACKEND_URL` | Java Spring Boot OBS 后端默认地址（默认 `http://localhost:8080`） |
| `CONFIG_ENCRYPTION_SECRET` | 服务端 AES-256-GCM 加密密钥（64 位十六进制字符串，用于加密存储在 `user_ai_configs` 中的模型 API Key） |

生成新的 32 字节加密密钥命令：

```bash
node -e "console.log(require('crypto').randomBytes(32).toString('hex'))"
```

---

## 第三步：双服务启动（Java 8080 + AI Assistant 3001）

### 终端 1：启动 Java OBS 后端（端口 `8080`）

在仓库根目录 `obs-live-overlay-kit/` 下执行：

```bash
mvn spring-boot:run
```

### 终端 2：启动 TypeScript AI 助手（端口 `3001`）

```bash
cd ai-assistant
npm install
npm run dev
```

启动完成后：
- Java OBS 控件中心：`http://localhost:8080/admin.html`
- OBS 透明浏览器源：`http://localhost:8080/overlay.html?modules=all`
- AI 智能操控副驾驶：`http://localhost:3001`

---

## 第四步：在 OBS Custom Browser Dock 中同时使用

推荐以下两种接入方式（均已针对 320px–460px OBS 窄屏侧边栏优化，无水平滚动条）：

### 方式 A：在原有控件中心内一键切换（最省空间）
1. OBS 菜单栏 → **停靠窗口（Docks）** → **自定义浏览器停靠窗口（Custom Browser Docks）**。
2. 名称填 `OBS 控件中心`，URL 填 `http://localhost:8080/admin.html`。
3. 在顶部标签栏点击新增的 **AI** 标签页，即可直接在面板内嵌使用 `http://localhost:3001`（也支持在输入框自定义端口或点击「新窗口 ↗」弹出；若未启动 3001 端口，Java 控件中心仍可完全独立运行）。

### 方式 B：并排挂载独立 AI 副驾驶 Dock（边操作边对话）
1. OBS 菜单栏 → **停靠窗口** → **自定义浏览器停靠窗口**。
2. 新增一条：名称填 `OBS AI 副驾驶`，URL 填 `http://localhost:3001`。
3. 登录后会自动引导打开 **「个人 API 与模型设置」** 抽屉：选择 OpenAI / Anthropic / Gemini / DeepSeek / 硅基流动 / 本地 Ollama，填写 Model 与 API Key，点击 **「⚡ 测试连通性」** 验证通过后保存即可开始自然语言控场！

---

## 动态 Skills 扩展指南

所有扩展技能均位于 `ai-assistant/skills/<skill-name>/SKILL.md`：

- 预置技能：
  - `skills/obs-theme-stylist/SKILL.md`（画面风格与极简/像素/Lottie 造型师）
  - `skills/pk-host-director/SKILL.md`（一句话开 PK + 倒计时导演）
  - `skills/danmaku-moderator/SKILL.md`（防刷屏 + 粉丝牌门槛 + 屏蔽词 + 礼物加时房管）
- 新增自定义技能时，只需新建 `ai-assistant/skills/my-skill/SKILL.md`（包含 `name`、`description`、`triggers`、`recommendedTools` 的 YAML frontmatter 与 Markdown 指令），然后在顶部状态栏点击 **⚡ Skills** → **↻ 重新扫描 Skills** 即可实时热加载，无需重启服务。

---

## 构建与单元测试验证

```bash
cd ai-assistant

# 运行全部 Vitest 单元测试（工具校验与 REST Mock、LangGraph 审批流、Skills 扫描、API Key 加解密）
npm test

# TypeScript 类型检查
npm run typecheck

# 生产构建验证
npm run build
```
