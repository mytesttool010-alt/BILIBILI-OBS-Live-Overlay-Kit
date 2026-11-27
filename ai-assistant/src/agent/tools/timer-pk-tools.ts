import { z } from 'zod';
import { defineObsTool } from './types';

export const timerControlSchema = z
  .object({
    action: z.enum(['start', 'pause', 'reset', 'adjust', 'time', 'mode', 'clock']),
    seconds: z
      .number()
      .int()
      .min(0)
      .max(86400)
      .optional()
      .describe('当 action=time 时必填：目标秒数（如 5 分钟为 300）'),
    delta: z
      .number()
      .int()
      .min(-86400)
      .max(86400)
      .optional()
      .describe('当 action=adjust 时必填：增减秒数，正数加时，负数减时'),
    mode: z
      .enum(['COUNTDOWN', 'COUNTUP'])
      .optional()
      .describe('当 action=mode 时必填：COUNTDOWN 或 COUNTUP'),
    timeZone: z.string().min(1).optional().describe('action=clock 可选：时区，如 Asia/Shanghai'),
    format: z
      .string()
      .min(1)
      .optional()
      .describe(
        'action=clock 可选：时钟显示格式（Java DateTimeFormatter 模板）。推荐标准格式：HH:mm:ss（24小时带秒）、HH:mm（24小时不带秒）、hh:mm:ss a（12小时带秒）、hh:mm a（12小时不带秒）、yyyy-MM-dd HH:mm:ss（完整日期时间带秒）、yyyy-MM-dd HH:mm（完整日期时间不带秒）。当用户要求“隐藏秒数”或“切换12/24小时制”时，请直接传入对应的标准 format。'
      ),
  })
  .superRefine((val, ctx) => {
    if (val.action === 'time' && val.seconds === undefined) {
      ctx.addIssue({
        code: 'custom',
        path: ['seconds'],
        message: 'action="time" 时必须提供 seconds 参数。',
      });
    }
    if (val.action === 'adjust' && val.delta === undefined) {
      ctx.addIssue({
        code: 'custom',
        path: ['delta'],
        message: 'action="adjust" 时必须提供 delta 参数。',
      });
    }
    if (val.action === 'mode' && val.mode === undefined) {
      ctx.addIssue({
        code: 'custom',
        path: ['mode'],
        message: 'action="mode" 时必须提供 mode 参数（COUNTDOWN 或 COUNTUP）。',
      });
    }
  });

export const timerControlTool = defineObsTool({
  name: 'timer_control',
  label: '计时器与时钟控制',
  description:
    '控制 OBS 计时器与数字时钟：支持 start（开始）、pause（暂停）、adjust（加减秒）、time（设目标时长）、clock（改时钟格式/时区）——均为低风险自动执行；以及 reset（重置清零当前计时）和 mode（切换正/倒计时模式，会中断当前计时）——属于高风险操作需人工审批。',
  schema: timerControlSchema,
  riskLevel: (input) =>
    input.action === 'reset' || input.action === 'mode' ? 'high' : 'low',
  describeImpact: (input) => {
    switch (input.action) {
      case 'reset':
        return '将重置计时器并清空当前已累计/剩余的实时计时进度，属于高风险操作。';
      case 'mode':
        return `将把计时器模式切换为 ${input.mode}，此操作会中断当前正在运行的计时状态，属于高风险操作。`;
      case 'start':
        return '启动/继续计时器。';
      case 'pause':
        return '暂停当前计时器。';
      case 'time':
        return `设置计时目标时长为 ${input.seconds} 秒。`;
      case 'adjust':
        return `调整当前计时器 ${input.delta && input.delta > 0 ? `+${input.delta}` : input.delta} 秒。`;
      case 'clock':
        return '更新数字时钟显示格式与时区配置。';
    }
  },
  summarizeArgs: (input) => {
    if (input.action === 'time') return `设置时长=${input.seconds}s`;
    if (input.action === 'adjust') return `增减时长=${input.delta}s`;
    if (input.action === 'mode') return `切换模式=${input.mode}`;
    if (input.action === 'clock') {
      const parts: string[] = [];
      if (input.format) parts.push(`格式=${input.format}`);
      if (input.timeZone) parts.push(`时区=${input.timeZone}`);
      return `时钟设置(${parts.join(', ') || '默认'})`;
    }
    return `操作=${input.action}`;
  },
  execute: async (input, { obsClient }) => {
    switch (input.action) {
      case 'start': {
        const data = await obsClient.startTimer();
        return { summary: '计时器已开始运行。', data };
      }
      case 'pause': {
        const data = await obsClient.pauseTimer();
        return { summary: '计时器已暂停。', data };
      }
      case 'reset': {
        const data = await obsClient.resetTimer();
        return { summary: '计时器已重置。', data };
      }
      case 'time': {
        const data = await obsClient.setTimerTime(input.seconds!);
        return { summary: `计时器目标时长已设为 ${input.seconds} 秒。`, data };
      }
      case 'adjust': {
        const data = await obsClient.adjustTimer(input.delta!);
        return {
          summary: `计时器已${input.delta! >= 0 ? '增加' : '减少'} ${Math.abs(input.delta!)} 秒。`,
          data,
        };
      }
      case 'mode': {
        const data = await obsClient.setTimerMode(input.mode!);
        return { summary: `计时器模式已切换为 ${input.mode}。`, data };
      }
      case 'clock': {
        const data = await obsClient.configureClock({
          timeZone: input.timeZone,
          format: input.format,
        });
        return { summary: '数字时钟格式配置已更新。', data };
      }
    }
  },
});

export const pkConfigureSchema = z
  .object({
    keywordA: z.string().min(1).optional().describe('A 阵营关键词'),
    keywordB: z.string().min(1).optional().describe('B 阵营关键词'),
    windowSeconds: z
      .number()
      .int()
      .min(0)
      .max(86400)
      .optional()
      .describe('滑动窗口秒数（WINDOW 模式生效，0 表示不限）'),
    thresholdHigh: z.number().int().min(1).optional().describe('大胜分差阈值（State 1/5）'),
    thresholdLow: z.number().int().min(0).optional().describe('平局分差阈值（State 3）'),
    mode: z
      .enum(['WINDOW', 'CUMULATIVE'])
      .optional()
      .describe('统计模式：WINDOW（滑动窗口）或 CUMULATIVE（全场累计）'),
  })
  .refine((v) => Object.keys(v).length > 0, {
    message: '至少需要提供一个 PK 配置参数。',
  });

export const pkConfigureTool = defineObsTool({
  name: 'pk_configure',
  label: '配置并启动 PK 引擎',
  description:
    '调用 POST /api/pk/configure 配置 PK 双方关键词（keywordA/keywordB）、大胜/平局分差阈值（thresholdHigh/thresholdLow）、统计模式（WINDOW/CUMULATIVE）与滑动窗口秒数，并启动 PK 引擎。',
  schema: pkConfigureSchema,
  riskLevel: 'low',
  describeImpact: (input) =>
    `更新 PK 规则：${input.keywordA ?? '保持A'} vs ${input.keywordB ?? '保持B'}（mode=${input.mode ?? '保持'}, high=${input.thresholdHigh ?? '保持'}, low=${input.thresholdLow ?? '保持'}）。`,
  summarizeArgs: (input) =>
    Object.entries(input)
      .map(([k, v]) => `${k}=${String(v)}`)
      .join('，'),
  execute: async (input, { obsClient }) => {
    const data = await obsClient.configurePk(input);
    return {
      summary: `PK 已配置并启动：${String(data.keywordA ?? input.keywordA)} vs ${String(data.keywordB ?? input.keywordB)}（模式 ${String(data.mode ?? '')}）。`,
      data,
    };
  },
});

export const pkSimulateStateTool = defineObsTool({
  name: 'pk_simulate_state',
  label: '预览 PK 五档动画状态',
  description:
    '调用 POST /api/pk/simulate 强制触发 PK 挂件预览 State 1（A大胜）～ State 5（B大胜），便于检查动画效果。',
  schema: z.object({
    state: z.number().int().min(1).max(5).describe('目标 PK 状态档位：1~5'),
  }),
  riskLevel: 'low',
  describeImpact: (input) => `在 OBS PK 挂件上预览 State ${input.state} 视觉状态。`,
  summarizeArgs: (input) => `预览 State ${input.state}`,
  execute: async (input, { obsClient }) => {
    const data = await obsClient.simulatePkState(input.state);
    return {
      summary: `已向 OBS 推送 PK 模拟状态 State ${input.state}。`,
      data,
    };
  },
});

export const pkResetOrStopTool = defineObsTool({
  name: 'pk_reset_or_stop',
  label: '重置比分或停止 PK',
  description:
    '高风险操作：调用 POST /api/pk/reset（清空当前 PK 比分并恢复 State 3）或 POST /api/pk/stop（停止 PK 引擎并清零比分）。会清除正在进行的投票数据，需人工审批。',
  schema: z.object({
    action: z.enum(['reset', 'stop']).describe('reset=仅清零比分继续统计；stop=停止 PK 并清零'),
  }),
  riskLevel: 'high',
  describeImpact: (input) =>
    input.action === 'stop'
      ? '将立即停止正在进行的 PK 引擎并清空双边票数、恢复 State 3，已累计票数不可恢复。'
      : '将清空当前正在进行的 PK 双边比分并重置为 State 3 平局状态，已累计票数不可恢复。',
  summarizeArgs: (input) => (input.action === 'stop' ? '停止 PK 并清零' : '清零 PK 比分'),
  execute: async (input, { obsClient }) => {
    const data =
      input.action === 'stop' ? await obsClient.stopPk() : await obsClient.resetPk();
    return {
      summary:
        input.action === 'stop'
          ? '已停止 PK 引擎并清零比分。'
          : '已重置 PK 比分并恢复 State 3。',
      data,
    };
  },
});
