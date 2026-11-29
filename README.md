
# <img src="src/main/resources/static/assets/logo.svg" alt="OBS船舵 Logo" width="38" height="38" style="vertical-align:middle;border-radius:8px;"> OBS船舵
插件介绍：https://www.bilibili.com/video/BV1S61VzHELD/
基于 **Java 17 + Spring Boot 3.4 + LangChain4j + WebSocket + 原生 ES6 前端（零 Node.js / 零构建依赖）** 开发的 **OBS船舵（OBS 直播扩展挂件、可视化中控台与 AI 智能操控副驾驶）** 一体化系统。

单条 Maven 命令即可同时启动 **四大实时直播浏览器源挂件**、**OBS 自定义停靠栏中控台（`admin.html`）** 与 **流式 Tool-Calling AI 副驾驶（`ai.html` / `3001` 独立端口）**。

---

## ✨ 核心特性

### 1. 四大高颜值 OBS 浏览器源挂件（`overlay.html`）
- **⏱ 数字时钟与正/倒计时器**：支持多时区与自定义日期/12/24h 格式、正计时/倒计时切换、快捷加减秒、倒计时归零红金闪烁与音效提醒。
- **💬 多平台直播弹幕引擎**：支持 **Bilibili 真实直播间**（Wbi 签名 + Brotli/Zlib 解压 + 可选 Cookie 解锁脱敏）、**斗鱼直播间**（STT 协议）与 **离线 Mock 仿真流**；内置 4 套视觉主题（霓虹气泡 / 透明背景 / 极简文字 / 像素风）、纵向弹幕墙与横向滚动双模式、屏蔽词过滤、滑动窗口防刷屏与粉丝牌等级门槛。
- **⚔ 5 阶段关键词互动 PK 引擎**：观众发送阵营关键词弹幕即可实时推动 `S1 ~ S5` 五阶段态势与胜负天平；支持 **CSS 拟态 / Lottie 矢量动画 / PNG 序列帧** 三种渲染引擎及实时投票飘字特效。我保留了五段矢量动画供大家测试（实则是忘了删了
- **🎵 网易云音乐黑胶播放卡片**：支持 **模式 A（Windows JNA 窗口标题零配置监听）** 与 **模式 B（本地 HTTP API 轮询，含封面、时长进度与滚动歌词）**，具备唱臂拨动与切歌平滑划入动效。

### 2. 纯 Java 内置 AI 智能操控副驾驶（`ai.html`）
- **🔌 动态多供应商模型热切换**：不写死静态模型 Bean，支持在前端「⚙ 模型设置」随时切换 **OpenAI**、**Anthropic Claude**、**Google Gemini** 及任意 **OpenAI-Compatible 接口**（DeepSeek、硅基流动 SiliconFlow、OneAPI、本地 Ollama / vLLM 等），内置「⚡ 测试连通性」一键探测。
- **🛠 14 个 OBS 全域操控工具（Tool Calling）**：覆盖全局状态感知、视觉主题切换、计时器控制、PK 规则与态势模拟、弹幕风控与直播间连接、网易云音乐配置及场景预设快照。
- **🛡 HITL 风险分级与人工审批闭环**：
  - **低风险操作**（查状态、改主题、启停计时器、加减时间、改 PK 关键词、单条屏蔽词增删等）：默认自动执行并实时流式反馈。
  - **高风险操作**（重置计时器、清零/停止 PK、清空/全量覆盖屏蔽词、连接/断开直播间弹幕流、应用预设覆盖全局配置）：**自动挂起执行**并在聊天流弹出交互式审批卡片，待主播点击「✓ 批准执行」或「✕ 拒绝」后再恢复执行并生成中文总结。
- **🧩 动态 Skills 热加载引擎**：自动扫描 `skills/*/SKILL.md`（YAML Frontmatter + Markdown 编排规范），支持在前端抽屉按需启用/禁用或一键热扫描重载，无需重启服务。
- **🔒 双存储模式与 AES-256-GCM 密钥保护**：
  - **本地免登录模式（默认开箱即用）**：无需注册外部账号，个人 API Key 经 **AES-256-GCM** 加密后保存在本机 `data/ai-local-config.json`，场景预设与工具审计日志保存在 `data/` 目录（已自动被 `.gitignore` 保护）。
  - **Supabase 云端多租户模式（可选）**：开启 `ai.auth-required=true` 后支持 Supabase 邮箱登录，透传用户 Bearer JWT 配合 Postgres RLS 实现云端配置、预设与审计日志隔离同步。

---

## 🏗 系统架构概览

```mermaid
flowchart LR
    subgraph OBS["OBS Studio"]
        BS["浏览器源 Browser Source<br/>/overlay.html?modules=all"]
        DockAdmin["控制中控台 Dock<br/>:8080/admin.html"]
        DockAI["AI 副驾驶 Dock<br/>:3001/ 或 :8080/ai.html"]
    end

    subgraph Boot["Spring Boot 3.4 一体化后端 (:8080 & :3001)"]
        WS["OverlayWebSocketHandler<br/>/ws/overlay 实时广播"]
        Services["四大业务服务<br/>Timer / Danmaku / PK / Music"]
        AiCtrl["AiAssistantController<br/>REST & SSE (/api/ai/**)"]
        Agent["ObsAgentOrchestrator<br/>LangChain4j + 14 Tools + HITL 审批"]
        Skills["SkillRegistryService<br/>skills/*/SKILL.md 热加载"]
        Gateway["ObsControlGateway<br/>本机零开销直调 / 远程 REST"]
        Store["CryptoService (AES-256-GCM)<br/>LocalAiStateStore / SupabaseRlsClient"]
    end

    DockAdmin -->|REST 控制| Services
    Services -->|WebSocket 推送| WS --> BS
    DockAI -->|SSE 流式对话 & 审批| AiCtrl --> Agent
    Agent --> Skills
    Agent --> Gateway --> Services
    AiCtrl --> Store
```

---

## 1. 环境要求与快速启动

- **JDK**：Java 17 及以上
- **Maven**：3.8 及以上

### 编译与运行单元测试

```bash
mvn clean test
```

### 启动服务（默认同时监听 `8080` 主端口与 `3001` AI 独立端口）

```bash
mvn spring-boot:run
```

或者打包后运行可执行 JAR：

```bash
mvn clean package -DskipTests
java -jar target/obs-live-overlay-kit-0.0.1-SNAPSHOT.jar
```

启动成功后可访问：
- **OBS 复合挂件预览页**：`http://localhost:8080/overlay.html?modules=all&debug=true`
- **OBS 可视化中控台（含 AI 标签页）**：`http://localhost:8080/admin.html`
- **AI 智能操控副驾驶独立页**：`http://localhost:3001/` 或 `http://localhost:8080/ai.html`

---

## 2. OBS 浏览器源（Browser Source）挂载 URL

在 OBS 的 **来源（Sources）→ 添加（+）→ 浏览器（Browser）** 中填入以下 URL（页面背景已适配完全透明）：

| 挂件类型 | URL | 说明 |
| --- | --- | --- |
| **全功能复合 Overlay** | `http://localhost:8080/overlay.html?modules=all` | 同时挂载四大挂件（四角 + 底部 HUD 布局） |
| **计时器 & 数字时钟** | `http://localhost:8080/overlay.html?modules=timer` | 独立挂载时钟与倒计时/正计时 |
| **直播弹幕墙 / 滚动弹幕** | `http://localhost:8080/overlay.html?modules=danmaku` | 独立挂载弹幕墙，支持 4 套主题与高能/礼物特效 |
| **关键词互动 PK 动画** | `http://localhost:8080/overlay.html?modules=pk` | 独立挂载 5 阶段 PK 挂件（CSS / Lottie / 序列帧） |
| **网易云音乐卡片** | `http://localhost:8080/overlay.html?modules=music` | 独立挂载黑胶旋转卡片与实时进度/歌词 |
| **自由组合多选** | `http://localhost:8080/overlay.html?modules=timer,music` | 逗号分隔，仅渲染并订阅指定模块 |

**可选 URL 查询参数：**
- `?style=default|minimal`：切换标准风格或极简输出模式（优先级高于全局风格开关）
- `?theme=neon|transparent|minimal|pixel`：指定弹幕主题（霓虹气泡 / 透明背景 / 极简文字 / 像素风）
- `?danmakuMode=wall|scroll`：指定纵向弹幕墙或横向滚动弹幕
- `?pkAnim=css|lottie|frames`：指定 PK 动画适配器（默认 `css`；自定义 Lottie / 序列帧资源可放入 `src/main/resources/static/assets/pk/`）
- `?sound=false`：关闭倒计时归零提示音
- `?debug=true`：常驻显示右下角 WebSocket 连接状态指示器

---

## 3. OBS 自定义停靠窗口（Custom Browser Docks）配置

1. 打开 OBS 顶部菜单：**停靠窗口（Docks）→ 自定义浏览器停靠窗口（Custom Browser Docks）**。
2. 按需添加以下停靠栏并点击 **应用（Apply）**：

| 停靠窗口名称 | URL | 用途 |
| --- | --- | --- |
| `OBS船舵` | `http://localhost:8080/admin.html` | 传统按钮中控台（含 `计时` / `弹幕` / `PK` / `音乐` / `联调` / `AI` 六大标签页） |
| `OBS船舵 · AI 副驾驶` | `http://localhost:3001/` 或 `http://localhost:8080/ai.html` | 独立停靠自然语言 AI 操控侧边栏（320px~460px 窄屏自适应） |

---

## 4. AI 智能操控副驾驶配置与使用指南

### 4.1 首次配置大模型与 API Key（默认本地免登录模式）
1. 打开 `http://localhost:3001/`（或 `http://localhost:8080/ai.html`），点击右上角 **「⚙ 模型设置」**。
2. 选择 **预设模板**（OpenAI / Claude / Gemini / DeepSeek / 硅基流动 / OneAPI / 本地 Ollama），填写对应的 **Model ID** 与 **API Key**。
3. 点击 **「⚡ 测试连通性」** 验证模型响应与延迟，确认无误后点击 **「保存配置」**。
4. 配置与加密后的 API Key 会自动保存在本机 `data/ai-local-config.json`（场景预设保存在 `data/ai-local-presets.json`，工具审计日志保存在 `data/ai-local-audit-logs.json`，均已在 `.gitignore` 中排除，不会随 Git 提交泄露）。

### 4.2 内置 14 个 OBS AI 操控工具与风险分级

| 工具名称 | 功能说明 | 风险分级 |
| --- | --- | --- |
| `obs_get_all_status` | 查询 Overlay、计时器、PK、弹幕、音乐模块的完整实时状态 | `low`（自动执行） |
| `obs_scan_pk_assets` | 扫描本地 `/assets/pk/` 目录下的 Lottie 与 PNG 序列帧素材 | `low`（自动执行） |
| `overlay_update_visual` | 切换全局风格（`default`/`minimal`）、弹幕主题、PK 动画引擎与音效开关 | `low`（自动执行） |
| `timer_control` | 启动（`start`）、暂停（`pause`）、设时间（`time`）、加减秒（`adjust`）、改时钟格式/时区（`clock`） | `low`（自动执行） |
| `timer_control` (`reset`/`mode`) | 重置计时器归零（`reset`）或切换正/倒计时模式（`mode`） | **`high`（弹窗审批）** |
| `pk_configure_rules` | 修改 PK 双方关键词、计票模式（滑动窗口/累计）、高低差值阈值与投票飘字样式 | `low`（自动执行） |
| `pk_simulate_state` | 手动推送 `S1 ~ S5` 态势或模拟阵营 A/B 刷票测试动效 | `low`（自动执行） |
| `pk_reset_or_stop` | 清零当前 PK 比分或停止本轮 PK 互动 | **`high`（弹窗审批）** |
| `danmaku_manage_blocked_words` (`add`/`remove`) | 新增或移除单个弹幕屏蔽词 | `low`（自动执行） |
| `danmaku_manage_blocked_words` (`replace_all`/`clear_all`) | 全量覆盖或清空整个屏蔽词库 | **`high`（弹窗审批）** |
| `danmaku_configure_protection_and_linkage` | 配置防刷屏窗口、粉丝牌等级门槛、PK 转发开关及礼物/关键词加减时规则 | `low`（自动执行） |
| `danmaku_connection_control` | 连接/切换 B 站或斗鱼真实直播间弹幕流、断开连接（Cookie 全链路自动脱敏） | **`high`（弹窗审批）** |
| `danmaku_send_mock` | 发送单条模拟测试弹幕（普通/高勋章/礼物）或启停自动仿真弹幕流 | `low`（自动执行） |
| `music_configure` | 切换网易云音乐监听模式（`A`/`B`）、开关歌词、清缓存、立即轮询或推送测试曲目 | `low`（自动执行） |
| `preset_save_current` | 采集当前 OBS 五大模块配置快照（自动剥离敏感凭据）并保存为场景预设 | `low`（自动执行） |
| `preset_apply` | 一键应用已保存的场景预设覆盖当前 OBS 全局配置 | **`high`（弹窗审批）** |

### 4.3 动态 Skills 扩展（`skills/*/SKILL.md`）
系统预置了 3 个领域技能（位于项目根目录 `skills/`）：
- `obs-theme-stylist`：OBS 直播间视觉风格与氛围搭配师
- `danmaku-moderator`：直播间弹幕风控与联动场控专家
- `pk-host-director`：互动 PK 赛事导演与节奏控场

你可以随时在 `skills/<自定义技能目录>/SKILL.md` 下新建技能文件，并在前端 **「🧩 Skills」** 抽屉中点击 **「↻ 重新扫描」** 实时热加载。

### 4.4 可选：开启 Supabase 云端多租户模式
若需使用 Supabase 邮箱认证与云端 Postgres RLS 同步：
1. 在 Supabase SQL Editor 中执行 `supabase/schema.sql` 创建 `user_ai_configs`、`user_obs_presets`、`agent_audit_logs` 三张表及 RLS 策略。
2. 将根目录 `.env.example` 复制为 `.env.local`，填入 `SUPABASE_URL`、`SUPABASE_PUBLISHABLE_KEY` 与 64 位十六进制 `CONFIG_ENCRYPTION_SECRET`。
3. 在 `src/main/resources/application.yml`（或环境变量）中将 `ai.auth-required` 设为 `true`（也可保持 `false`，在前端主动点击右上角登录按钮切换为云端账号会话）。

---

## 5. 离线全链路联调指南

未开播时，可同时打开预览页 `http://localhost:8080/overlay.html?modules=all&debug=true`、中控台 `http://localhost:8080/admin.html` 与 AI 副驾驶 `http://localhost:3001/` 进行验证：

1. **验证 WebSocket 连通性**：观察中控台或 AI 副驾驶顶部状态栏的 `OBS 在线 · 1`（绿色圆点），确认浏览器源已连接 `ws://localhost:8080/ws/overlay`。
2. **验证计时器挂件**：在 `计时` 标签页设置目标时长并点击 **▶ 开始**，或对 AI 说 *“帮我把倒计时设为 15 分钟并启动”*。
3. **验证弹幕墙与主题切换**：在 `联调` 标签页发送测试弹幕/礼物，或对 AI 说 *“切到赛博霓虹主题，开启纵向弹幕墙，再发一条礼物测试弹幕”*。
4. **验证 5 阶段 PK 引擎**：在 `PK` 标签页设置关键词并通过 `S1 ~ S5` 测试态势过渡，或对 AI 说 *“开启一局‘火锅’对决‘烧烤’的 PK，窗口 45 秒”*。
5. **验证高风险操作人工审批（HITL）**：对 AI 说 *“帮我重置计时器并清空所有屏蔽词”*，观察聊天流自动暂停并弹出红色高风险审批卡片，点击 **「✓ 批准执行」** 验证恢复执行与审计日志落盘。
