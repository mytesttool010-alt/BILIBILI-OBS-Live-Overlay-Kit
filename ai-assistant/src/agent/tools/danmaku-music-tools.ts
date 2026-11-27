import { z } from 'zod';
import { defineObsTool } from './types';

export const danmakuManageBlockedWordsSchema = z
  .object({
    action: z
      .enum(['add', 'remove', 'replace_all', 'clear'])
      .describe(
        'add=新增单个屏蔽词（低风险）；remove=删除单个屏蔽词（低风险）；replace_all=批量覆盖全部屏蔽词（高风险）；clear=清空所有屏蔽词（高风险）'
      ),
    word: z.string().min(1).optional().describe('action=add 或 remove 时的目标屏蔽词'),
    words: z
      .array(z.string().min(1))
      .optional()
      .describe('action=replace_all 时的新屏蔽词完整列表'),
  })
  .superRefine((val, ctx) => {
    if ((val.action === 'add' || val.action === 'remove') && !val.word?.trim()) {
      ctx.addIssue({
        code: 'custom',
        path: ['word'],
        message: `action="${val.action}" 时必须提供非空 word 参数。`,
      });
    }
    if (val.action === 'replace_all' && !Array.isArray(val.words)) {
      ctx.addIssue({
        code: 'custom',
        path: ['words'],
        message: 'action="replace_all" 时必须提供 words 字符串数组。',
      });
    }
  });

export const danmakuManageBlockedWordsTool = defineObsTool({
  name: 'danmaku_manage_blocked_words',
  label: '管理弹幕屏蔽词',
  description:
    '管理直播间弹幕屏蔽词：新增单个屏蔽词（add -> POST /api/danmaku/blocked-words）或移除单个词（remove）为低风险自动执行；批量覆盖全部屏蔽词（replace_all）或清空屏蔽词（clear）属于高风险操作，需人工审批。',
  schema: danmakuManageBlockedWordsSchema,
  riskLevel: (input) =>
    input.action === 'replace_all' || input.action === 'clear' ? 'high' : 'low',
  describeImpact: (input) => {
    switch (input.action) {
      case 'add':
        return `新增单个弹幕屏蔽词「${input.word}」。`;
      case 'remove':
        return `移除单个弹幕屏蔽词「${input.word}」。`;
      case 'replace_all':
        return `将用 ${input.words?.length ?? 0} 个新屏蔽词整体覆盖现有屏蔽词列表，原有未包含的屏蔽词将被移除，属于高风险操作。`;
      case 'clear':
        return '将清空直播间所有现有弹幕屏蔽词，可能导致恶意或广告弹幕直接上屏，属于高风险操作。';
    }
  },
  summarizeArgs: (input) => {
    if (input.action === 'add') return `新增屏蔽词「${input.word}」`;
    if (input.action === 'remove') return `移除屏蔽词「${input.word}」`;
    if (input.action === 'clear') return '清空全部屏蔽词';
    return `批量覆盖屏蔽词（${input.words?.join('、') ?? ''}）`;
  },
  execute: async (input, { obsClient }) => {
    if (input.action === 'add') {
      const data = await obsClient.addBlockedWord(input.word!.trim());
      return { summary: `已新增屏蔽词「${input.word!.trim()}」。`, data };
    }
    if (input.action === 'remove') {
      const data = await obsClient.removeBlockedWord(input.word!.trim());
      return { summary: `已移除屏蔽词「${input.word!.trim()}」。`, data };
    }
    if (input.action === 'clear') {
      const data = await obsClient.updateDanmakuFilters({ blockedWords: [] });
      return { summary: '已清空全部弹幕屏蔽词。', data };
    }
    const cleanWords = (input.words ?? []).map((w) => w.trim()).filter(Boolean);
    const data = await obsClient.updateDanmakuFilters({ blockedWords: cleanWords });
    return {
      summary: `已批量覆盖屏蔽词列表（共 ${cleanWords.length} 个）。`,
      data,
    };
  },
});

export const danmakuFiltersAndLinkageSchema = z
  .object({
    filterSpam: z.boolean().optional().describe('是否开启同用户防刷屏节流'),
    spamWindowMillis: z
      .number()
      .int()
      .min(500)
      .max(60000)
      .optional()
      .describe('防刷屏检测时间窗口（毫秒），如 3 秒填 3000'),
    spamMaxMessages: z
      .number()
      .int()
      .min(1)
      .max(50)
      .optional()
      .describe('防刷屏窗口内同用户允许发送的最大弹幕数'),
    minimumBadgeEnabled: z.boolean().optional().describe('是否开启粉丝勋章等级门槛'),
    minimumBadgeLevel: z
      .number()
      .int()
      .min(0)
      .max(100)
      .optional()
      .describe('最低粉丝勋章等级（0~100）'),
    pkForwardingEnabled: z.boolean().optional().describe('是否将弹幕转发给 PK 引擎'),
    timerLinkageEnabled: z
      .boolean()
      .optional()
      .describe('是否启用礼物/关键词联动计时器'),
    giftTimerDeltaSeconds: z
      .number()
      .int()
      .min(-3600)
      .max(3600)
      .optional()
      .describe('收到礼物时给计时器增减的秒数（正数加时，负数减时）'),
    keywordTimerRules: z
      .record(z.string().min(1), z.number().int().min(-3600).max(3600))
      .optional()
      .describe('关键词触发计时器增减秒映射，例如 {"加时": 30}'),
  })
  .refine((v) => Object.keys(v).length > 0, {
    message: '至少需要提供一个过滤或联动规则参数。',
  });

export const danmakuConfigureFiltersAndLinkageTool = defineObsTool({
  name: 'danmaku_configure_filters_and_linkage',
  label: '配置弹幕过滤与跨模块联动',
  description:
    '更新弹幕防刷屏节流、粉丝勋章等级门槛（POST /api/danmaku/filters）以及 PK 转发、礼物加减时、关键词加减时规则（POST /api/danmaku/linkage）。',
  schema: danmakuFiltersAndLinkageSchema,
  riskLevel: 'low',
  describeImpact: (input) =>
    `更新弹幕过滤与联动参数：${Object.keys(input).join('、')}。`,
  summarizeArgs: (input) =>
    Object.entries(input)
      .map(([k, v]) => `${k}=${typeof v === 'object' ? JSON.stringify(v) : String(v)}`)
      .join('；'),
  execute: async (input, { obsClient }) => {
    const hasFilterFields =
      input.filterSpam !== undefined ||
      input.spamWindowMillis !== undefined ||
      input.spamMaxMessages !== undefined ||
      input.minimumBadgeEnabled !== undefined ||
      input.minimumBadgeLevel !== undefined;

    const hasLinkageFields =
      input.pkForwardingEnabled !== undefined ||
      input.timerLinkageEnabled !== undefined ||
      input.giftTimerDeltaSeconds !== undefined ||
      input.keywordTimerRules !== undefined;

    let latestStatus: Record<string, unknown> = {};
    const updatedParts: string[] = [];

    if (hasFilterFields) {
      latestStatus = await obsClient.updateDanmakuFilters({
        filterSpam: input.filterSpam,
        spamWindowMillis: input.spamWindowMillis,
        spamMaxMessages: input.spamMaxMessages,
        minimumBadgeEnabled: input.minimumBadgeEnabled,
        minimumBadgeLevel: input.minimumBadgeLevel,
      });
      updatedParts.push('过滤规则');
    }

    if (hasLinkageFields) {
      latestStatus = await obsClient.updateDanmakuLinkage({
        pkForwardingEnabled: input.pkForwardingEnabled,
        timerLinkageEnabled: input.timerLinkageEnabled,
        giftTimerDeltaSeconds: input.giftTimerDeltaSeconds,
        keywordTimerRules: input.keywordTimerRules,
      });
      updatedParts.push('跨模块联动');
    }

    return {
      summary: `已更新弹幕${updatedParts.join('与')}配置。`,
      data: latestStatus,
    };
  },
});

export const danmakuConnectionSchema = z
  .object({
    action: z.enum(['connect', 'disconnect']).describe('connect=连接/切换直播间；disconnect=断开直播间连接'),
    platform: z
      .enum(['bilibili', 'douyu', 'mock'])
      .optional()
      .describe('目标直播平台（action=connect 时可选）'),
    roomId: z.string().min(1).optional().describe('目标直播间房间号（action=connect 时建议提供）'),
    cookie: z
      .string()
      .optional()
      .describe('可选的 B 站浏览器 Cookie（绝不记录明文到审计日志）'),
  })
  .superRefine((val, ctx) => {
    if (val.action === 'connect' && !val.platform && !val.roomId) {
      ctx.addIssue({
        code: 'custom',
        path: ['roomId'],
        message: 'action="connect" 时请至少指定 platform 或 roomId。',
      });
    }
  });

export const danmakuConnectionTool = defineObsTool({
  name: 'danmaku_connection',
  label: '连接或断开直播间弹幕',
  description:
    '高风险操作：调用 POST /api/danmaku/connect 连接或切换直播间（bilibili / douyu / mock），或调用 POST /api/danmaku/disconnect 断开当前弹幕长连接。会影响实时弹幕接收，需人工审批。',
  schema: danmakuConnectionSchema,
  riskLevel: 'high',
  describeImpact: (input) =>
    input.action === 'disconnect'
      ? '将立即断开当前直播间弹幕长连接并停止自动重连，OBS 画面将停止接收真实观众弹幕。'
      : `将切换/连接至 ${input.platform ?? '当前平台'} 直播间 ${input.roomId ?? '当前房间'}，会中断原有房间连接。`,
  summarizeArgs: (input) =>
    input.action === 'disconnect'
      ? '断开当前弹幕连接'
      : `连接直播间 platform=${input.platform ?? '默认'}, roomId=${input.roomId ?? '默认'}${input.cookie ? ', 含自定义Cookie(已脱敏)' : ''}`,
  sanitizeArgsForAudit: (input) => ({
    action: input.action,
    ...(input.platform ? { platform: input.platform } : {}),
    ...(input.roomId ? { roomId: input.roomId } : {}),
    ...(input.cookie ? { cookieProvided: true } : {}),
  }),
  execute: async (input, { obsClient }) => {
    if (input.action === 'disconnect') {
      const data = await obsClient.disconnectDanmaku();
      return { summary: '已断开直播间弹幕连接。', data };
    }
    const data = await obsClient.connectDanmaku({
      platform: input.platform,
      roomId: input.roomId,
      cookie: input.cookie,
    });
    return {
      summary: `已发起连接至 ${String(data.platform ?? input.platform ?? '')} 房间 ${String(data.roomId ?? input.roomId ?? '')}。`,
      data,
    };
  },
});

export const danmakuSendMockSchema = z.object({
  content: z.string().min(1).optional().describe('模拟弹幕正文内容'),
  username: z.string().min(1).optional().describe('模拟发送者用户名'),
  badgeName: z.string().optional().describe('模拟粉丝牌名称'),
  badgeLevel: z.number().int().min(0).max(100).optional().describe('模拟粉丝牌等级'),
  isGift: z.boolean().optional().describe('是否为礼物高亮弹幕'),
  random: z.boolean().optional().describe('是否随机生成一条测试弹幕'),
});

export const danmakuSendMockTool = defineObsTool({
  name: 'danmaku_send_mock',
  label: '发送模拟测试弹幕',
  description:
    '调用 POST /api/danmaku/mock 向 OBS 画面注入一条模拟普通弹幕、高能勋章或礼物弹幕，供主播未开播时预览效果。',
  schema: danmakuSendMockSchema,
  riskLevel: 'low',
  describeImpact: (input) =>
    input.random
      ? '发送一条随机模拟测试弹幕至 OBS 画面。'
      : `发送模拟${input.isGift ? '礼物' : ''}弹幕「${input.content ?? '默认测试弹幕'}」。`,
  summarizeArgs: (input) =>
    input.random
      ? '随机测试弹幕'
      : `${input.username ?? '测试观众'}: ${input.content ?? '(随机)'}${input.isGift ? ' [礼物]' : ''}`,
  execute: async (input, { obsClient }) => {
    const data = await obsClient.sendMockDanmaku(input);
    return {
      summary: `已发送模拟${input.isGift ? '礼物' : ''}弹幕（delivered=${String(data.delivered ?? true)}）。`,
      data,
    };
  },
});

export const musicConfigureSchema = z
  .object({
    listenerMode: z
      .enum(['MODE_A', 'MODE_B'])
      .optional()
      .describe('监听模式：MODE_A（Windows 本地窗口监听）或 MODE_B（本地 HTTP API 轮询）'),
    localApiUrl: z
      .string()
      .url()
      .optional()
      .describe('模式 B 本地网易云 HTTP API 地址，例如 http://localhost:3000'),
    lyricsEnabled: z.boolean().optional().describe('是否开启歌词滚动展示'),
    pollIntervalMillis: z
      .number()
      .int()
      .min(500)
      .max(60000)
      .optional()
      .describe('后台轮询间隔（毫秒）'),
    clearCache: z.boolean().optional().describe('是否清空歌曲元数据与歌词本地缓存'),
    pollNow: z.boolean().optional().describe('是否立即触发一次轮询刷新'),
    testTrack: z
      .object({
        songName: z.string().min(1).optional(),
        artist: z.string().min(1).optional(),
        album: z.string().optional(),
        coverUrl: z.string().optional(),
        duration: z.number().int().min(0).optional(),
        progress: z.number().int().min(0).optional(),
        isPlaying: z.boolean().optional(),
        lyric: z.string().optional(),
      })
      .optional()
      .describe('可选：推送一条模拟测试歌曲信息到 OBS 音乐卡片'),
  })
  .refine((v) => Object.keys(v).length > 0, {
    message: '至少需要提供一个网易云音乐配置或操作参数。',
  });

export const musicConfigureTool = defineObsTool({
  name: 'music_configure',
  label: '网易云音乐挂件控制',
  description:
    '控制 OBS 网易云音乐监听模块：切换 MODE_A（窗口监听）/ MODE_B（本地 API）、修改本地 API 地址、开关歌词、调整轮询间隔、推送模拟测试歌曲、立即刷新或清空缓存。',
  schema: musicConfigureSchema,
  riskLevel: 'low',
  describeImpact: (input) => {
    const actions: string[] = [];
    if (input.listenerMode) actions.push(`监听模式=${input.listenerMode}`);
    if (input.localApiUrl) actions.push(`API地址=${input.localApiUrl}`);
    if (input.lyricsEnabled !== undefined) actions.push(`歌词=${input.lyricsEnabled ? '开' : '关'}`);
    if (input.testTrack) actions.push(`推送测试歌曲「${input.testTrack.songName ?? '默认'}」`);
    if (input.clearCache) actions.push('清空缓存');
    if (input.pollNow) actions.push('立即刷新');
    return `更新音乐挂件设置：${actions.join('、') || '配置更新'}。`;
  },
  summarizeArgs: (input) =>
    Object.entries(input)
      .map(([k, v]) => `${k}=${typeof v === 'object' ? JSON.stringify(v) : String(v)}`)
      .join('；'),
  execute: async (input, { obsClient }) => {
    let latest: Record<string, unknown> = {};
    const done: string[] = [];

    if (
      input.listenerMode !== undefined ||
      input.localApiUrl !== undefined ||
      input.lyricsEnabled !== undefined ||
      input.pollIntervalMillis !== undefined
    ) {
      latest = await obsClient.configureMusic({
        listenerMode: input.listenerMode,
        localApiUrl: input.localApiUrl,
        lyricsEnabled: input.lyricsEnabled,
        pollIntervalMillis: input.pollIntervalMillis,
      });
      done.push('监听配置已更新');
    }

    if (input.clearCache) {
      latest = await obsClient.clearMusicCache();
      done.push('缓存已清空');
    }

    if (input.testTrack) {
      latest = await obsClient.pushTestTrack(input.testTrack);
      done.push(`已推送测试歌曲「${input.testTrack.songName ?? '示例歌曲'}」`);
    }

    if (input.pollNow) {
      latest = await obsClient.pollMusicNow();
      done.push('已立即触发轮询');
    }

    return {
      summary: `网易云音乐操作完成：${done.join('；')}。`,
      data: latest,
    };
  },
});
