import { z } from 'zod';
import { defineObsTool } from './types';

const frameSourcePatternSchema = z.object({
  pattern: z.string().min(1),
  count: z.number().int().min(1).max(2000),
  startIndex: z.number().int().min(0).optional(),
  pad: z.number().int().min(0).max(8).optional(),
});

const frameSourceValueSchema = z.union([
  z.string().min(1),
  z.array(z.string().min(1)).min(1),
  frameSourcePatternSchema,
]);

const pkLottieUrlsSchema = z
  .object({
    '1': z.string().min(1).optional(),
    '2': z.string().min(1).optional(),
    '3': z.string().min(1).optional(),
    '4': z.string().min(1).optional(),
    '5': z.string().min(1).optional(),
  })
  .describe('State 1~5 对应的 Lottie JSON 路径映射（按需填写键 "1"~"5"）');

const pkFrameSourcesSchema = z
  .object({
    '1': frameSourceValueSchema.optional(),
    '2': frameSourceValueSchema.optional(),
    '3': frameSourceValueSchema.optional(),
    '4': frameSourceValueSchema.optional(),
    '5': frameSourceValueSchema.optional(),
  })
  .describe('State 1~5 对应的 GIF / PNG 序列帧资源映射（按需填写键 "1"~"5"）');

const pkVoteConfigSchema = z
  .object({
    enabled: z.boolean().optional(),
    preset: z.string().min(1).optional(),
    template: z.string().optional(),
    customText: z.string().optional(),
    textA: z.string().optional(),
    textB: z.string().optional(),
    position: z
      .enum(['bottom-center', 'bottom-left', 'bottom-right', 'top-center'])
      .optional(),
    maxItems: z.number().int().min(1).max(8).optional(),
    durationMs: z.number().int().min(1000).max(20000).optional(),
  })
  .strict();

export const obsGetAllStatusTool = defineObsTool({
  name: 'obs_get_all_status',
  label: '获取 OBS 全量状态',
  description:
    '并发拉取 OBS 后端 /api/overlay/status、/api/timer/status、/api/pk/status、/api/danmaku/status 与 /api/music/status，返回当前所有模块的完整实时状态（只读）。',
  schema: z.object({}).strict(),
  riskLevel: 'low',
  describeImpact: () => '只读查询当前 OBS 后端五大模块实时状态，不会产生副作用。',
  summarizeArgs: () => '无参数（全量只读查询）',
  execute: async (_input, { obsClient }) => {
    const status = await obsClient.getAllStatus();
    const clients =
      typeof status.overlay?.connectedClients === 'number'
        ? status.overlay.connectedClients
        : 0;
    const style =
      (status.overlay?.visualConfig as Record<string, unknown> | undefined)
        ?.overlayStyle ?? 'default';
    return {
      summary: `已拉取 OBS 全量状态（在线浏览器源 ${clients} 个，风格 ${String(style)}）`,
      data: status,
    };
  },
});

export const obsScanPkAssetsTool = defineObsTool({
  name: 'obs_scan_pk_assets',
  label: '扫描 PK 动画素材',
  description:
    '调用 GET /api/overlay/pk-assets 实时扫描本地 assets/pk/ 目录，返回可用的 Lottie JSON、GIF 与 PNG 序列帧资源以及推荐的 State 1-5 映射。',
  schema: z.object({}).strict(),
  riskLevel: 'low',
  describeImpact: () => '只读扫描本地 assets/pk/ 素材目录，不会修改任何配置。',
  summarizeArgs: () => '扫描 assets/pk/',
  execute: async (_input, { obsClient }) => {
    const assets = await obsClient.scanPkAssets();
    const lottieCount = Array.isArray(assets.lottieFiles) ? assets.lottieFiles.length : 0;
    const frameCount = Array.isArray(assets.frameGroups) ? assets.frameGroups.length : 0;
    return {
      summary: `扫描完成：发现 ${lottieCount} 个 Lottie 文件，${frameCount} 组序列帧/GIF 素材。`,
      data: assets,
    };
  },
});

export const overlayUpdateVisualSchema = z
  .object({
    overlayStyle: z.enum(['default', 'minimal']).optional(),
    danmakuTheme: z.enum(['neon', 'transparent', 'minimal', 'pixel']).optional(),
    danmakuMode: z.enum(['wall', 'scroll']).optional(),
    pkAnimMode: z.enum(['css', 'lottie', 'frames']).optional(),
    pkFps: z.number().int().min(1).max(60).optional(),
    pkStatsDisplayMode: z.enum(['bar', 'text']).optional(),
    pkStageFit: z.enum(['cover', 'contain']).optional(),
    timerSound: z.boolean().optional(),
    pkLottieUrls: pkLottieUrlsSchema.optional(),
    pkFrameSources: pkFrameSourcesSchema.optional(),
    pkVoteConfig: pkVoteConfigSchema.optional(),
  })
  .refine((obj) => Object.keys(obj).length > 0, {
    message: '至少需要提供一个外观配置项。',
  });

export const overlayUpdateVisualTool = defineObsTool({
  name: 'overlay_update_visual',
  label: '更新 OBS 外观与动画配置',
  description:
    '调用 POST /api/overlay/config 实时更新并广播全局视觉风格（default/minimal）、弹幕主题（neon/transparent/minimal/pixel）、弹幕展现形式（wall/scroll）、PK 动画模式（css/lottie/frames）、序列帧 FPS、PK 数据统计形式（bar/text）、画面适配（cover/contain）、计时器归零音效、Lottie/序列帧 URL 映射以及投票播报配置。',
  schema: overlayUpdateVisualSchema,
  riskLevel: 'low',
  describeImpact: (input) => {
    const keys = Object.keys(input).join(', ');
    return `立即更新并向 OBS 浏览器源广播外观配置：${keys}。`;
  },
  summarizeArgs: (input) =>
    Object.entries(input)
      .map(([k, v]) => `${k}=${typeof v === 'object' ? JSON.stringify(v) : String(v)}`)
      .join('；'),
  execute: async (input, { obsClient }) => {
    const result = await obsClient.updateOverlayConfig(input as Record<string, unknown>);
    return {
      summary: `已更新 OBS 外观配置（${Object.keys(input).join('、')}）并同步至浏览器源。`,
      data: result,
    };
  },
});
