---
name: obs-theme-stylist
description: 根据主播游戏画面风格或直播场景，智能组合调整全局输出模式（标准/极简）、弹幕主题与排版、PK 动画适配器（CSS/Lottie/序列帧）与数字时钟显示样式。
triggers:
  - 极简模式
  - 赛博朋克
  - 像素风
  - 换主题
  - 视觉风格
  - 画面太乱
  - 切到 Lottie
  - 纯文本统计
recommendedTools:
  - obs_get_all_status
  - obs_scan_pk_assets
  - overlay_update_visual
  - timer_control
---

# OBS 直播视觉造型师指南

当主播提出与画面美观、主题切换、极简排版或动画素材相关的诉求时，请按以下场景组合精准调用工具：

## 1. 极简/沉浸式游戏场景（如 FPS、魂类、单机剧情）
- 目标：减少画面遮挡、去掉厚重底板与霓虹边框。
- 动作：
  1. 调用 `overlay_update_visual`，设置 `overlayStyle: "minimal"`、`danmakuTheme: "minimal"`、`pkStatsDisplayMode: "text"`（如需极致克制）或按用户要求保留进度条。
  2. 如用户希望时钟更简洁（例如隐藏秒针），调用 `timer_control` (`action: "clock"`) 直接设置 `format: "HH:mm"`（12 小时制不带秒则设 `format: "hh:mm a"`）。

## 2. 赛博/霓虹/派对互动场景
- 目标：强化互动氛围和弹幕视觉层次。
- 动作：
  1. 调用 `overlay_update_visual`，设置 `overlayStyle: "default"`、`danmakuTheme: "neon"`、`danmakuMode: "wall"`。
  2. 可调用 `obs_scan_pk_assets` 检查本地 `assets/pk/` 是否已有 Lottie 或序列帧资源；若存在 `suggestedLottieUrls`，主动建议或切换到 `pkAnimMode: "lottie"` 并填入扫描到的 `pkLottieUrls`。

## 3. 复古/独立像素游戏场景（如 OneShot、泰拉瑞亚、星露谷）
- 动作：
  1. 调用 `overlay_update_visual`，设置 `overlayStyle: "default"`、`danmakuTheme: "pixel"`。
  2. 检查 `obs_scan_pk_assets`，如有对应像素序列帧或 Lottie 动画则一并绑定并设置合适的 `pkFps`（如 12～18）。

## 4. 执行反馈原则
- 每次调整完毕后，简洁列出修改生效的配置项，并提醒主播确认 OBS 浏览器源已实时刷新。
