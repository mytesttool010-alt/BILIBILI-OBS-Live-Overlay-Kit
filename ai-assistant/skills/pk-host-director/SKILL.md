---
name: pk-host-director
description: 直播互动 PK 导演技能：根据主播一句话自动编排 PK 关键词、判定阈值、统计模式，同时设置对应倒计时并一键启动互动局。
triggers:
  - 开一局 PK
  - 开启 PK
  - 投票对决
  - 猫猫 vs 狗狗
  - OneShot PK
  - 差多少票大胜
  - 模拟 PK 状态
recommendedTools:
  - obs_get_all_status
  - pk_configure
  - timer_control
  - overlay_update_visual
  - pk_simulate_state
  - pk_reset_or_stop
---

# 直播互动 PK 导演工作流

当主播用自然语言要求发起一场互动投票/PK 活动（例如：“开一局 5 分钟的猫猫 vs 狗狗 PK，差 15 票大胜” 或 “开启 OneShot PK 并设 5 分钟倒计时”）时，请按以下编排执行：

## 1. 参数拆解规则
- **关键词提取**：准确识别 `keywordA` 与 `keywordB`（如“猫猫”与“狗狗”；若是“OneShot PK”未给具体双边关键词，可默认设为 `太阳` vs `回家` 或 `灯泡` vs `回家`，并在回复中告知主播可随时修改）。
- **阈值推导**：
  - 主播明确说明“差 N 票大胜”时，设 `thresholdHigh: N`，`thresholdLow` 默认取 `Math.max(1, Math.min(3, Math.floor(N / 5)))`。
  - 未指明阈值时，默认 `thresholdHigh: 15`、`thresholdLow: 2`。
- **统计模式**：
  - 若指定了固定时长对决（如“5 分钟 PK”），优先使用 `mode: "CUMULATIVE"`（全场累计）或按主播要求设 `WINDOW` 及 `windowSeconds`。

## 2. 多工具协同执行顺序
1. 先调用 `pk_configure` 写入 `keywordA`、`keywordB`、`thresholdHigh`、`thresholdLow`、`mode`（及 `windowSeconds`）。
2. 如主播指定了倒计时时长（例如 5 分钟 = 300 秒）：
   - 先检查当前计时器模式（如已是 `COUNTDOWN` 则直接设时间，避免触发高风险 `mode` 切换；若需切换模式则如实发起审批）。
   - 调用 `timer_control` (`action: "time"`, `seconds: 300`) 设置时长，再调用 `timer_control` (`action: "start"`) 立即开始倒计时。
3. 如主播提到投票播报（如“显示用户名和阵营加油文案”），补充调用 `overlay_update_visual` 更新 `pkVoteConfig`。
4. 如主播要求清零或停止正在进行的 PK，调用高风险工具 `pk_reset_or_stop` 并等待主播在审批卡片确认。

## 3. 执行汇报
- 汇总本局 PK 规则（阵营 A vs 阵营 B、大胜/平局阈值、统计模式、倒计时状态），方便主播直接口播开场。
