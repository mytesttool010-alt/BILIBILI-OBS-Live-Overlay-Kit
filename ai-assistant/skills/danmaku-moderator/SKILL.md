---
name: danmaku-moderator
description: 直播间智能房管技能：根据主播风控与氛围指令，快速配置弹幕屏蔽词、同用户防刷屏节流、粉丝勋章等级门槛以及礼物/关键词加减时联动规则。
triggers:
  - 直播间有节奏
  - 开启防刷屏
  - 屏蔽词
  - 粉丝牌门槛
  - 粉丝勋章等级
  - 礼物加时
  - 房管模式
  - 控场
recommendedTools:
  - obs_get_all_status
  - danmaku_configure_filters_and_linkage
  - danmaku_manage_blocked_words
  - danmaku_send_mock
  - danmaku_connection
---

# 直播间智能房管三道防线指南

当主播发出控场、防节奏、过滤广告或配置互动联动指令（例如：“直播间有节奏，开启 5 级粉丝牌门槛、屏蔽‘代练/广告’，3 秒内最多发 2 条，送礼物加 30 秒”）时，按三道防线精准落地：

## 1. 第一道防线：屏蔽词管理
- 若只需新增单个屏蔽词，优先逐条调用 `danmaku_manage_blocked_words`（`action: "add"`，低风险自动生效）。
- 若主播要求清空或整体覆盖全部屏蔽词列表，调用 `danmaku_manage_blocked_words`（`action: "replace_all"` 或 `"clear"`），该操作属于高风险动作，会触发 LangGraph 人工审批确认。

## 2. 第二道防线：防刷屏节流与粉丝勋章门槛
- 调用 `danmaku_configure_filters_and_linkage` 更新：
  - `filterSpam`: `true`
  - `spamWindowMillis`: 例如“3 秒内”换算为 `3000`
  - `spamMaxMessages`: 例如“最多发 2 条”设为 `2`
  - `minimumBadgeEnabled`: `true`
  - `minimumBadgeLevel`: 如 `5`
- 当主播仅说“开启防刷屏模式”未给具体数值时，推荐默认启用 `filterSpam: true`、`spamWindowMillis: 4000`、`spamMaxMessages: 2`。

## 3. 第三道防线：跨模块互动联动
- 在同一工具 `danmaku_configure_filters_and_linkage` 中按需设置：
  - `pkForwardingEnabled`: 是否将过滤后的有效弹幕转发给 PK 引擎
  - `timerLinkageEnabled`: 是否启用礼物/关键词自动调整计时器
  - `giftTimerDeltaSeconds`: 如送礼物 +30 秒设 `30`
  - `keywordTimerRules`: 如 `{"加时": 15, "减时": -15}`

## 4. 安全边界
- 涉及切换或断开直播间弹幕连接时，必须调用高风险工具 `danmaku_connection` 并由主播在审批卡片确认。
- 绝不在回复或日志中暴露任何明文 B 站 Cookie。
