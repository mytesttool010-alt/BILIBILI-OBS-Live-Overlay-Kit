# OBS Live Overlay Kit

基于 **Java 17 + Spring Boot 3 + WebSocket + 原生 ES6 前端（零构建）** 开发的 OBS 直播扩展挂件与控制台系统，支持数字时钟/倒计时、多平台直播弹幕墙、5 阶段关键词互动 PK 动画及网易云音乐正在播放卡片。

---

## 1. 环境要求与启动命令

- **JDK**：Java 17 及以上
- **Maven**：3.8 及以上

### 编译打包与运行测试

```bash
mvn clean package
```

### 启动后台服务（默认监听 `8080` 端口）

```bash
mvn spring-boot:run
```

或者运行打包后的 JAR：

```bash
java -jar target/obs-live-overlay-kit-0.0.1-SNAPSHOT.jar
```

关键配置位于 `src/main/resources/application.yml`（端口、时钟与计时器默认参数、弹幕平台/房间号/屏蔽词/防刷屏/加减时规则、PK 默认关键词与高低阈值、网易云音乐监听模式与本地 API 地址）。

---

## 2. OBS 浏览器源（Browser Source）挂载 URL

在 OBS 的 **来源（Sources）→ 添加（+）→ 浏览器（Browser）** 中填入以下 URL（背景已适配完全透明）：

| 挂件类型 | URL | 说明 |
| --- | --- | --- |
| **全功能复合 Overlay** | `http://localhost:8080/overlay.html?modules=all` | 同时挂载四大挂件（四角 + 底部 HUD 布局） |
| **计时器 & 数字时钟** | `http://localhost:8080/overlay.html?modules=timer` | 独立挂载时钟与倒计时/正计时 |
| **直播弹幕墙 / 滚动弹幕** | `http://localhost:8080/overlay.html?modules=danmaku` | 独立挂载弹幕墙，支持 4 套主题与高能/礼物特效 |
| **关键词互动 PK 动画** | `http://localhost:8080/overlay.html?modules=pk` | 独立挂载 5 阶段 PK 挂件（CSS / Lottie / 序列帧） |
| **网易云音乐卡片** | `http://localhost:8080/overlay.html?modules=music` | 独立挂载黑胶旋转卡片与实时进度/歌词 |
| **自由组合多选** | `http://localhost:8080/overlay.html?modules=timer,music` | 逗号分隔，仅渲染并订阅指定模块 |

**可选 URL 参数：**
- `?style=default|minimal`：切换标准风格或极简输出模式（优先级高于 `admin.html` 全局风格开关）
- `?theme=neon|transparent|minimal|pixel`：指定弹幕主题（霓虹气泡 / 透明背景 / 极简文字 / 像素风）
- `?danmakuMode=wall|scroll`：指定纵向弹幕墙或横向滚动弹幕
- `?pkAnim=css|lottie|frames`：指定 PK 动画适配器（默认 `css`；自定义 Lottie / 序列帧资源可放入 `src/main/resources/static/assets/pk/`）
- `?sound=false`：关闭倒计时归零提示音
- `?debug=true`：常驻显示右下角 WebSocket 连接状态指示器

---

## 3. OBS 自定义控制 Dock 配置步骤

1. 先运行 `mvn spring-boot:run` 启动本服务。
2. 打开 OBS 顶部菜单：**停靠窗口（Docks）→ 自定义浏览器停靠窗口（Custom Browser Docks）**。
3. 填写配置：
   - **停靠窗口名称**：`直播扩展控件中心`
   - **URL**：`http://localhost:8080/admin.html`
4. 点击 **应用（Apply）**，将弹出的暗色紧凑侧边栏拖拽停靠到 OBS 主界面左侧或右侧即可随时操控。

---

## 4. 使用 `admin.html` 离线联调四大挂件流程

未开播时，可同时打开预览页 `http://localhost:8080/overlay.html?modules=all&debug=true` 与控制面板 `http://localhost:8080/admin.html` 进行全链路验证：

1. **验证 WebSocket 连通性**
   - 观察 `admin.html` 顶部状态栏的 `WS: 1`（绿色圆点），确认 OBS 浏览器源已连上 `ws://localhost:8080/ws/overlay`。
2. **验证计时器挂件（`计时` 标签页）**
   - 设置目标时长（如 `0` 分 `12` 秒）→ 点击 **应用目标时长** → 点击 **▶ 开始**。
   - 测试快捷 `+30s` / `+60s` / `-30s` 按钮及 12/24 小时制切换；待倒计时归零时观察红金闪烁提醒与提示音。
3. **验证弹幕墙与主题切换（`弹幕` & `联调` 标签页）**
   - 在 `联调` 标签页分别点击 **发送普通弹幕**、**发送高能勋章**、**★ 发送礼物弹幕** 或 **开启自动弹幕流**，观察普通弹幕、高勋章高亮与礼物流光进场效果。
   - 在 `弹幕` 标签页切换 **视觉主题（霓虹气泡 / 透明背景 / 极简文字 / 像素风）** 与 **展现形式（纵向弹幕墙 / 横向滚动）** 并点击 **应用到 OBS 画面**，确认画风实时生效；可添加屏蔽词验证过滤拦截计数。
4. **验证 5 阶段 PK 动画引擎（`PK` & `联调` 标签页）**
   - 在 `PK` 标签页配置 `keywordA` / `keywordB`（如 `原神` vs `崩坏`）并保存，或切换 **CSS / Lottie / 序列帧** 动画模式。
   - 在 `联调` 标签页依次点击 **S1 ~ S5** 快捷按钮，观察 `state-1` 至 `state-5` 视觉平滑过渡与进度条动态倾斜；点击 **+1 弹幕投给 A / B** 验证弹幕引擎到 PK 引擎的实时联动统计。
5. **验证网易云音乐卡片（`音乐` & `联调` 标签页）**
   - 在 `联调` 标签页点击 **▶ 推送播放中**、**❚❚ 推送暂停态** 及 **⏭ 切换另一首演示切歌动效**，观察黑胶唱片旋转启停、唱臂拨动、切歌划入动画、进度条推进与滚动歌词行。
   - 实际直播时可在 `音乐` 标签页按需切换 **模式 A（Windows JNA 窗口监听）** 或 **模式 B（本地 HTTP API 轮询）**。
