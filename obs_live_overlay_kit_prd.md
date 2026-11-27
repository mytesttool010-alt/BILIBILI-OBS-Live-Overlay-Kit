# OBS 直播扩展组件系统（Java + WebSocket + Web）项目开发说明书（PRD）

## 1. 项目概述与系统架构

### 1.1 项目简介

本项目旨在使用 Java 编写后台核心逻辑，结合 Web 前端（HTML5/CSS3/JS/Vue）进行视觉渲染，通过 OBS 软件的浏览器源（Browser Source）**和**自定义浏览器 Dock（Custom Browser Docks）实现高可定制化的直播挂件系统。

### 1.2 整体架构图

```
                     ┌────────────────────────┐
                     │   直播平台（B站/斗鱼等） │
                     └───────────┬────────────┘
                                 │（弹幕 HTTP/WS）
                                 ▼
┌─────────────────────────────────────────────────────────────────────────┐
│ Java 后台服务（Spring Boot + WebFlux / WebSocket）                       │
│                                                                         │
│ ┌────────────────┐ ┌────────────────┐ ┌──────────────────┐ ┌──────────┐ │
│ │ 计时/时钟模块   │ │ 弹幕抓取&解析  │ │ 弹幕互动动画引擎 │ │ 网易云监听│ │
│ └───────┬────────┘ └───────┬────────┘ └────────┬─────────┘ └────┬─────┘ │
│         └──────────────────┼───────────────────┘                │       │
│                            ▼                                    │       │
│                   WebSocket 广播推送引擎                         │       │
└────────────────────────────┬────────────────────────────────────┼───────┘
                             │（JSON Events）                     │（Local API）
                             ▼                                    ▼
┌─────────────────────────────────────────────────────────────────────────┐
│ Web 渲染前端（Browser Source Overlay / Admin Dock）                      │
│                                                                         │
│  [挂件 1：数字时钟 & 倒计时]   [挂件 2：滚动弹幕/弹幕墙]                  │
│  [挂件 3：关键词互动 PK 动画]  [挂件 4：网易云正在播放卡片]               │
└─────────────────────────────────────────────────────────────────────────┘

```

## 2. 核心功能模块详细设计

### 2.1 计时器 & 时间显示模块（Timer & Clock）

#### 功能描述

在直播画面中显示实时当前时间，并提供下播倒计时、惩罚计时器或自定义倒计时功能。

#### 核心需求

1. **数字时钟（Clock）**

   * 支持 12/24 小时制切换。

   * 支持秒针显示开关、时区设置、自定义时间格式（如 `YYYY-MM-DD HH:mm:ss`）。

2. **倒计时 / 正计时器（Timer）**

   * **倒计时模式**：设定目标时间，归零后触发指定事件（如播放音效、动画提醒、广播 WebSocket 信号）。

   * **正计时模式**：记录开播时长（从 `00:00:00` 开始递增）。

   * **动态增减时间**：支持通过 Web 控制台或特定的弹幕指令（如收到礼物/特定弹幕）实时给倒计时增加或减少 N 秒。

### 2.2 直播弹幕抓取与显示模块（Danmaku Engine）

#### 功能描述

实时捕获直播间弹幕、礼物、高能事件，并在直播画面中渲染出风格化的弹幕墙或横向/纵向滚动弹幕。

#### 核心需求

1. **多平台协议对接**

   * 基于 WebSocket/TCP 长连接对接直播平台弹幕接口（提供配置项设置房间号 Room ID）。

   * 过滤规则：支持设置屏蔽词、过滤机器刷屏弹幕、按用户等级/勋章筛选。

2. **Web 端渲染展示**

   * **样式自定义**：提供多种主题样式（透明背景、霓虹气泡、极简文字、像素风）。

   * **性能优化**：弹幕队列机制，防止高并发弹幕（高能时刻）卡顿或爆屏；自动清理超屏元素。

   * **特效支持**：大额礼物/舰队/高能弹幕高亮展示及进场动画。

### 2.3 弹幕互动动画引擎（Keyword Battle / PK Animation）

#### 功能描述

通过监听实时弹幕中的两种指定关键词（如 `关键词 A` vs `关键词 B`），在指定统计窗口（例如最近 30 秒或全场累计）内比较两者数量，实时决定 Web 端视觉动画的状态切换。

#### 5 阶段状态逻辑模型

根据两个关键词的数量对比，动画引擎必须在以下 5 种状态（State 1～State 5）中平滑切换：

| 状态标识 | 阶段名称 | 触发条件关系 | 视觉表现示例 | 
| ----- | ----- | ----- | ----- | 
| **State 1** | **A 绝对优势** | `Count(A) - Count(B) ≥ Threshold_high` | 动画 A 占据全屏/巨大化，背景变为 A 主题色 | 
| **State 2** | **A 微弱领先** | `0 < Count(A) - Count(B) < Threshold_high` | 动画 A 占据优势，进度条向 B 侧倾斜 | 
| **State 3** | **平局 / 势均力敌** | `Count(A) == Count(B)` 或 `|Count(A) - Count(B)| ≤ Threshold_low` | 双方平衡动画态、中立状态动画（打平默认状态） | 
| **State 4** | **B 微弱领先** | `0 < Count(B) - Count(A) < Threshold_high` | 动画 B 占据优势，进度条向 A 侧倾斜 | 
| **State 5** | **B 绝对优势** | `Count(B) - Count(A) ≥ Threshold_high` | 动画 B 占据全屏/巨大化，背景变为 B 主题色 | 

#### 自定义动画配置规范

前端必须支持以下三种动画定义方式：

1. **CSS Class / Keyframe 模式**：通过切换 CSS 类名控制元素的形变、颜色、缩放与位移。

2. **Lottie 矢量动画模式**：传入 5 个不同状态的 Lottie JSON 动画文件地址，根据状态平滑过渡播放。

3. **Spine / GIF / PNG 序列帧模式**：支持自定义图片资源路径与动画播放速率。

### 2.4 网易云音乐信息展示模块（NetEase Music Display）

#### 功能描述

实时捕获主播本地网易云音乐客户端当前正在播放的歌曲信息，并在画面中渲染精致的音乐卡片。

#### 核心需求

1. **数据获取机制（支持两种模式选一或双备选）**

   * **模式 A（本地 Windows 窗口标题/内存监听）**：Java 后台通过 JNA 监听本地网易云音乐窗口标题（格式通常为 `歌名 - 歌手`），并通过网易云公有 API 匹配封面图与歌词。

   * **模式 B（本地 HTTP 代理/网易云 Web API 监听）**：通过本地端口抓包或第三方 API 接口轮询获取播放进度、总时长、歌词、专辑封面。

2. **渲染展示**

   * 展示专辑封面、歌名、歌手名、唱片旋转动画、当前播放进度条。

   * 切歌时的淡入淡出 / 划入动画。

   * 支持歌词实时滚动显示（可选开关）。

## 3. 接口与 WebSocket 通信协议设计

Java 后台与 Web 前端采用统一的 JSON 格式，通过 WebSocket `ws://localhost:8080/ws/overlay` 进行实时双向通信。

### 3.1 数据包通用格式（JSON Schema）

```
{
  "event": "EVENT_TYPE",
  "timestamp": 1700000000000,
  "data": {}
}

```

### 3.2 核心事件 Payload 协议规范

#### 1. 倒计时/时钟更新事件（`TIMER_UPDATE`）

```
{
  "event": "TIMER_UPDATE",
  "timestamp": 1700000000000,
  "data": {
    "sysTime": "21:30:00",
    "timerMode": "COUNTDOWN",
    "remainingSeconds": 3600,
    "formattedTimer": "01:00:00",
    "isRunning": true
  }
}

```

#### 2. 弹幕事件（`DANMAKU_MESSAGE`）

```
{
  "event": "DANMAKU_MESSAGE",
  "timestamp": 1700000000000,
  "data": {
    "userId": "10086",
    "username": "主播小迷弟",
    "userAvatar": "http://...",
    "content": "666 这一波太强了",
    "badgeName": "高能",
    "badgeLevel": 20,
    "isGift": false
  }
}

```

#### 3. 互动 PK 动画状态更新事件（`PK_STATE_CHANGE`）

```
{
  "event": "PK_STATE_CHANGE",
  "timestamp": 1700000000000,
  "data": {
    "keywordA": "原神",
    "keywordB": "崩坏",
    "countA": 120,
    "countB": 120,
    "ratioA": 0.5,
    "ratioB": 0.5,
    "currentState": 3,
    "prevState": 2,
    "reason": "TIE_OR_THRESHOLD_MATCH"
  }
}

```

#### 4. 网易云正在播放事件（`MUSIC_UPDATE`）

```
{
  "event": "MUSIC_UPDATE",
  "timestamp": 1700000000000,
  "data": {
    "songName": "海阔天空",
    "artist": "Beyond",
    "album": "乐与怒",
    "coverUrl": "http://p1.music.126.net/...",
    "duration": 325,
    "progress": 112,
    "isPlaying": true
  }
}

```

## 4. Web 渲染层与 OBS 接入规范

### 4.1 页面 URL 结构设计

前端采用模块化路由，既支持独立模块挂载，也支持全功能复合挂载。

* **全功能 Overlay URL**：`http://localhost:8080/overlay.html?modules=all`

* **独立组件挂载 URL**

  * 计时器：`http://localhost:8080/overlay.html?modules=timer`

  * 弹幕墙：`http://localhost:8080/overlay.html?modules=danmaku`

  * 弹幕互动 PK：`http://localhost:8080/overlay.html?modules=pk`

  * 音乐卡片：`http://localhost:8080/overlay.html?modules=music`

* **OBS 自定义控制 Dock UI**：`http://localhost:8080/admin.html`

### 4.2 OBS 自定义 Browser Dock 配置流程

1. 启动 Java 项目。

2. 打开 OBS 顶部菜单：**查看（View）→ 停靠窗口（Docks）→ 自定义浏览器 Dock（Custom Browser Docks）**。

3. 窗口名称填入：`直播扩展控件中心`。

4. URL 填入：`http://localhost:8080/admin.html`。

5. 应用后即可将控制面板直接拖拽放置在 OBS 界面内部。

## 5. 项目工程目录结构（Java + Vue/Static）

```
obs-live-overlay-kit/
├── src/
│   ├── main/
│   │   ├── java/com/obs/overlay/
│   │   │   ├── ObsOverlayApplication.java         // 启动类
│   │   │   ├── config/                            // WebSocket & Web 跨域配置
│   │   │   │   ├── WebSocketConfig.java
│   │   │   │   └── AppProperties.java
│   │   │   ├── controller/                        // REST API（提供给 Admin 页面）
│   │   │   │   ├── TimerController.java
│   │   │   │   ├── PkController.java
│   │   │   │   └── MusicController.java
│   │   │   ├── service/                           // 核心业务逻辑
│   │   │   │   ├── TimerService.java              // 计时器线程管理
│   │   │   │   ├── DanmakuFetcherService.java     // 弹幕平台抓取引擎
│   │   │   │   ├── PkEngineService.java           // 5 状态 PK 逻辑判定引擎
│   │   │   │   └── NeteaseMusicService.java       // 网易云音乐监听器
│   │   │   └── websocket/                         // WebSocket 广播与消息推拉
│   │   │       ├── OverlayWebSocketHandler.java
│   │   │       └── MessageBroadcaster.java
│   │   └── resources/
│   │       ├── application.yml                    // 配置文件
│   │       └── static/                            // Web 渲染前端静态资源
│   │           ├── admin.html                     // OBS 内置 Dock 管理面板
│   │           ├── overlay.html                   // OBS 浏览器源渲染主入口
│   │           ├── css/                           // 样式与 5 种状态动画定义
│   │           ├── js/                            // Vue3 / WebSocket 客户端
│   │           └── assets/                        // 自定义动画 Lottie / 图片资源
└── pom.xml                                        // Spring Boot & 依赖定义

```

## 6. Codex 开发指导与提示词（Prompts for Codex）

在将本开发书分批提交给 Codex 或 AI 代码助手时，建议按以下步骤顺序生成。若你**已经让 AI 完成了原版 Step 1 和 Step 2**，请先执行下方的「**Step 1–2 缺口补全 Prompt**」，再继续执行 **Step 3 至 Step 8**。

### Step 1：项目骨架与 WebSocket 通信构建（完整参考版）

**Prompt：**

> 请基于 Spring Boot 3（Java 17+，包名 `com.obs.overlay`）生成 `obs-live-overlay-kit` 项目骨架：
>
> 1. 在 `pom.xml` 中引入 `spring-boot-starter-web`、`spring-boot-starter-websocket`、`jackson-databind`、`lombok`（以及后续所需的 `jna-platform`）。
>
> 2. 创建统一事件封装类（如 `WsEvent<T>`），包含 `event`（String）、`timestamp`（long）、`data`（T）三个字段，符合 `{"event":"EVENT_TYPE","timestamp":1700000000000,"data":{}}` 格式。
>
> 3. 编写 `config/WebSocketConfig.java`（注册端点 `/ws/overlay`，允许跨域 `setAllowedOriginPatterns("*")`）与 `config/AppProperties.java`（映射 `application.yml` 中的房间号、PK 阈值、音乐监听模式等配置）。
>
> 4. 编写 `websocket/OverlayWebSocketHandler.java`（线程安全维护已连接 `WebSocketSession` 集合，处理连接建立、关闭与异常清理）与 `websocket/MessageBroadcaster.java` 单例组件（提供 `broadcast(String event, Object data)` 方法，自动序列化为统一 JSON 并广播给所有在线客户端）。
>
> 5. 配置全局 CORS 与 `src/main/resources/static/` 静态资源映射，创建 `application.yml` 基础配置。

### Step 2：弹幕互动 5-State 引擎与控制接口实现（完整参考版）

**Prompt：**

> 请编写 `service/PkEngineService.java` 与 `controller/PkController.java`：
>
> 1. `PkEngineService` 支持配置 `keywordA`、`keywordB`、`thresholdHigh`（默认 10）、`thresholdLow`（默认 2）、统计模式（`WINDOW` 最近 N 秒滑动窗口，默认 30 秒；或 `CUMULATIVE` 全场累计）。
>
> 2. 提供 `onDanmaku(String content)` 方法接收弹幕文本，匹配关键词计数（注意线程安全与滑动窗口过期清理）。
>
> 3. 按 5 阶段状态模型实时计算状态：
>
>    * State 1（A 绝对优势）：`countA - countB >= thresholdHigh`
>
>    * State 2（A 微弱领先）：`0 < countA - countB < thresholdHigh`
>
>    * State 3（平局/势均力敌）：`countA == countB` 或 `|countA - countB| <= thresholdLow`
>
>    * State 4（B 微弱领先）：`0 < countB - countA < thresholdHigh`
>
>    * State 5（B 绝对优势）：`countB - countA >= thresholdHigh` 注意判定优先级（先判定绝对优势与平局阈值，再判定微弱领先，避免条件重叠）。
>
> 4. 当状态变化或计数变化时，调用 `MessageBroadcaster` 广播 `PK_STATE_CHANGE` 事件，`data` 必须包含：`keywordA`、`keywordB`、`countA`、`countB`、`ratioA`、`ratioB`、`currentState`、`prevState`、`reason`。
>
> 5. 编写 `PkController.java` 提供 REST API：查询当前 PK 状态、更新关键词与阈值/窗口模式、重置计数、手动触发指定状态（供测试用）。

### Step 1–2 缺口补全（若已用旧版 Prompt 完成前两步，请执行此步）

**Prompt：**

> 请检查当前已生成的 Step 1 和 Step 2 代码，补全以下与 PRD 协议对齐的缺失部分（保持现有可用逻辑不被破坏）：
>
> 1. 确认 WebSocket 端点路径严格为 `/ws/overlay`，且广播的所有消息都使用统一 JSON 外壳 `{"event": "...", "timestamp": ..., "data": {...}}`。
>
> 2. 补充 `config/AppProperties.java` 与 `application.yml`，预留计时器、弹幕房间号与屏蔽词、PK 窗口与高低阈值、网易云音乐监听模式（`A`/`B`）的配置项。
>
> 3. 确认 `PkEngineService` 的 `PK_STATE_CHANGE` 事件 `data` 字段完整包含 `keywordA`、`keywordB`、`countA`、`countB`、`ratioA`、`ratioB`、`currentState`、`prevState`、`reason`，并支持 `thresholdHigh`、`thresholdLow` 以及滑动窗口/累计模式切换。
>
> 4. 若尚未创建 `controller/PkController.java`，请补全其 REST API（获取状态、修改关键词与阈值、重置、模拟触发状态）。

### Step 3：计时器与数字时钟模块实现（`TimerService` + `TimerController`）

**Prompt：**

> 请基于 PRD 第 2.1 节和第 3.2 节，编写 `service/TimerService.java` 与 `controller/TimerController.java`：
>
> 1. **数字时钟功能**：支持 12/24 小时制切换、是否显示秒、时区设置（默认 `Asia/Shanghai`）、自定义格式化（如 `HH:mm:ss` 或 `YYYY-MM-DD HH:mm:ss`）。
>
> 2. **计时器功能**：
>
>    * 支持 `COUNTDOWN`（倒计时）与 `COUNTUP`（正计时，从 `00:00:00` 递增）两种模式。
>
>    * 使用定时调度线程（`ScheduledExecutorService`）每秒更新一次，格式化为 `HH:mm:ss`。
>
>    * 提供启动、暂停、重置、设置目标秒数，以及 `adjustSeconds(int delta)` 动态增减秒数方法（供控制台或弹幕礼物指令调用，注意下限保护不小于 0）。
>
>    * 当倒计时归零时自动停止，并额外广播一次归零提醒信号（可在 `TIMER_UPDATE` 中附带或发送结束事件），便于前端播放音效/动画。
>
> 3. 每秒推送或状态变更时，通过 `MessageBroadcaster` 发送 `TIMER_UPDATE` 事件，`data` 包含：`sysTime`、`timerMode`、`remainingSeconds`、`formattedTimer`、`isRunning`（如有额外时钟配置字段可一并携带）。
>
> 4. 在 `TimerController.java` 中提供对应的 REST API（获取状态、切换模式、设置时间、开始/暂停/重置、增减秒数、修改时钟格式）。

### Step 4：弹幕抓取、过滤与模块联动引擎（`DanmakuFetcherService`）

**Prompt：**

> 请基于 PRD 第 2.2 节和第 3.2 节，编写 `service/DanmakuFetcherService.java`（及可选的弹幕配置 Controller）：
>
> 1. **平台协议对接与抽象**：定义弹幕客户端连接接口，支持配置 `platform`（如 B 站/斗鱼）和 `roomId`，通过 WebSocket/TCP 长连接（或可扩展适配器模式）接入直播间弹幕，支持动态更换房间号重连与断线自动重连。同时提供**本地模拟弹幕（Mock）方法**，便于未开播时测试。
>
> 2. **过滤与防刷屏**：实现屏蔽词列表过滤（支持动态增删）、同一用户高频刷屏节流、以及按用户等级/粉丝勋章等级（`badgeLevel`）筛选的开关与阈值配置。
>
> 3. **事件广播**：通过过滤的弹幕、礼物或高能事件，通过 `MessageBroadcaster` 广播 `DANMAKU_MESSAGE` 事件，`data` 严格包含：`userId`、`username`、`userAvatar`、`content`、`badgeName`、`badgeLevel`、`isGift`。
>
> 4. **跨模块联动**：
>
>    * 将普通弹幕文本自动转发给 `PkEngineService.onDanmaku(content)` 驱动 PK 统计。
>
>    * 支持配置弹幕/礼物加减时规则（例如收到特定关键词弹幕或 `isGift == true` 时，调用 `TimerService.adjustSeconds(delta)` 动态增减倒计时）。

### Step 5：网易云音乐监听与展示后台（`NeteaseMusicService` + `MusicController`）

**Prompt：**

> 请基于 PRD 第 2.4 节和第 3.2 节，编写 `service/NeteaseMusicService.java` 与 `controller/MusicController.java`：
>
> 1. **双模式数据获取（可通过配置或接口切换）**：
>
>    * **模式 A（Windows 本地窗口监听）**：使用 JNA 遍历/查找本地网易云音乐进程窗口标题（通常格式为 `歌名 - 歌手`），解析出 `songName` 和 `artist`，并调用网易云搜索/详情接口匹配 `album`、`coverUrl`、`duration` 与歌词（加本地缓存避免重复请求）。注意非 Windows 环境下的优雅降级与异常捕获。
>
>    * **模式 B（本地 HTTP API / 代理轮询）**：定时轮询配置的本地网易云 API 地址（如 `http://localhost:3000`），获取当前播放歌曲、播放进度 `progress`、总时长 `duration`、播放状态 `isPlaying`、封面与歌词。
>
> 2. **状态检测与推送**：后台定时轮询（如每 1～2 秒），当歌曲切换、播放/暂停状态变化或进度更新时，通过 `MessageBroadcaster` 广播 `MUSIC_UPDATE` 事件，`data` 包含：`songName`、`artist`、`album`、`coverUrl`、`duration`、`progress`、`isPlaying`（可扩展歌词字段 `lyric`）。
>
> 3. 在 `MusicController.java` 中提供 REST API：查询当前播放信息、切换监听模式（`MODE_A` / `MODE_B`）、配置本地 API 地址、开启/关闭歌词、手动推送测试歌曲数据。

### Step 6：Web 渲染层与 OBS 浏览器源前端（`overlay.html` + `css/` + `js/`）

**Prompt：**

> 请基于 PRD 第 2、3、4 节，编写 `src/main/resources/static/overlay.html` 及其关联的 `css/`、`js/` 文件（可使用原生 ES6 或 Vue 3 CDN，保持零构建直接可用）：
>
> 1. **OBS 透明适配与模块路由**：
>
>    * 页面背景完全透明（`background: transparent; overflow: hidden;`），适配 OBS Browser Source。
>
>    * 解析 URL 查询参数 `?modules=...`，支持 `all`、`timer`、`danmaku`、`pk`、`music`（支持逗号分隔多选，如 `?modules=timer,music`），仅渲染并激活指定模块。
>
> 2. **WebSocket 通信客户端（`js/ws-client.js`）**：
>
>    * 连接 `ws://localhost:8080/ws/overlay`，实现断线指数退避自动重连与心跳/状态指示。
>
>    * 接收 `TIMER_UPDATE`、`DANMAKU_MESSAGE`、`PK_STATE_CHANGE`、`MUSIC_UPDATE` 并分发给对应渲染模块。
>
> 3. **四大挂件视觉实现**：
>
>    * **计时器挂件**：展示实时系统时钟与倒计时/正计时大字号数字，倒计时归零时触发闪烁/提醒动效（可选提示音）。
>
>    * **弹幕墙/滚动弹幕挂件**：支持主题切换（透明背景、霓虹气泡、极简文字、像素风）；实现弹幕缓冲队列限制同屏最大数量防止高并发卡顿，元素滑出或超时后自动从 DOM 移除；对 `isGift === true` 或高 `badgeLevel` 弹幕展示高亮边框与进场动画。
>
>    * **关键词 PK 动画挂件**：根据 `currentState`（1～5）平滑切换容器类名 `state-1` 至 `state-5`，展示 `keywordA` vs `keywordB` 比分与动态倾斜进度条；同时封装三种动画渲染适配器：**CSS Class/Keyframe 模式**、**Lottie 矢量模式**（引入 lottie-web）、**GIF/PNG 序列帧模式**（可配置资源路径与帧率）。
>
>    * **网易云音乐卡片挂件**：展示专辑封面、唱片旋转动画（随 `isPlaying` 启停）、歌名/歌手、实时进度条，切歌时带淡入淡出或划入动画，支持可选的歌词滚动行。

### Step 7：OBS 自定义控制 Dock 管理面板（`admin.html`）

**Prompt：**

> 请基于 PRD 第 4.2 节与第 5 节，编写 `src/main/resources/static/admin.html`（及配套样式/脚本）：
>
> 1. **UI 布局规范**：专为 OBS「自定义浏览器 Dock」窄屏侧边栏设计，采用紧凑暗色系（Dark Theme，类似 OBS 原生色调），使用标签页或折叠卡片分区，无需水平滚动条。
>
> 2. **控制台功能区（对接后台 REST API）**：
>
>    * **计时器控制**：切换 12/24 小时制与时间格式、切换倒计时/正计时、设置初始分钟/秒数、开始/暂停/重置按钮、快捷 `+30s / +60s / -30s` 按钮。
>
>    * **弹幕引擎控制**：输入直播间 Room ID 并连接/断开、管理屏蔽词与等级过滤阈值、切换前端弹幕主题样式。
>
>    * **互动 PK 控制**：设置 `keywordA` 与 `keywordB`、调整 `thresholdHigh` / `thresholdLow` 与统计窗口秒数、选择动画模式（CSS / Lottie / 序列帧）、一键重置比分。
>
>    * **网易云监听控制**：切换模式 A（窗口监听）与模式 B（API 轮询）、开关歌词显示。
>
> 3. **本地联调与模拟测试面板**：提供快捷测试按钮（发送模拟普通弹幕/礼物弹幕、手动切换 PK State 1～5、推送模拟歌曲信息、显示当前 WebSocket 在线客户端数），方便主播在未开播状态下直接预览 OBS 画面效果。

### Step 8：本地联调与运行验证清单

**Prompt：**

> 请基于以上所有模块，帮我执行一次项目完整性检查并补充缺失的集成代码：
>
> 1. 检查 `pom.xml` 依赖是否完整、Java 版本与 Spring Boot 3 插件配置是否正确，确保 `mvn clean package` 可顺利编译。
>
> 2. 检查 `application.yml` 是否包含端口（8080）、默认房间号、PK 默认关键词与阈值、音乐监听模式等完整配置项。
>
> 3. 编写一个简短的 `README.md`（或启动说明），列出：`mvn spring-boot:run` 启动命令、OBS Browser Source 添加 URL 列表、Custom Browser Dock 配置步骤，以及使用 `admin.html` 模拟测试四大挂件的验证流程。