import { describe, expect, it, vi } from 'vitest';
import {
  ALL_OBS_TOOLS,
  executeObsToolDirect,
  inspectObsToolCall,
  toJsonSchemaParameters,
} from '@/agent/tools';
import { ObsBackendClient, sanitizeSnapshotData } from '@/lib/obs-client';

function createMockFetch() {
  const calls: Array<{ url: string; method: string; body?: unknown }> = [];

  const fetchImpl = vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
    const url = String(input);
    const method = init?.method || 'GET';
    const body =
      typeof init?.body === 'string' && init.body ? JSON.parse(init.body) : undefined;
    calls.push({ url, method, body });

    if (url.endsWith('/api/overlay/status')) {
      return new Response(
        JSON.stringify({
          connectedClients: 2,
          wsEndpoint: '/ws/overlay',
          visualConfig: { overlayStyle: 'minimal', danmakuTheme: 'minimal' },
        }),
        { status: 200 }
      );
    }
    if (url.endsWith('/api/timer/status')) {
      return new Response(
        JSON.stringify({ timerMode: 'COUNTDOWN', targetSeconds: 300, isRunning: false }),
        { status: 200 }
      );
    }
    if (url.endsWith('/api/pk/status')) {
      return new Response(
        JSON.stringify({ keywordA: '猫猫', keywordB: '狗狗', mode: 'CUMULATIVE', currentState: 3 }),
        { status: 200 }
      );
    }
    if (url.endsWith('/api/danmaku/status')) {
      return new Response(
        JSON.stringify({
          platform: 'bilibili',
          roomId: '22637261',
          hasCookie: true,
          cookie: 'SESSDATA=should-be-stripped',
          blockedWords: ['广告'],
        }),
        { status: 200 }
      );
    }
    if (url.endsWith('/api/music/status')) {
      return new Response(
        JSON.stringify({ listenerMode: 'MODE_A', lyricsEnabled: true }),
        { status: 200 }
      );
    }
    if (url.endsWith('/api/overlay/config')) {
      return new Response(
        JSON.stringify({ connectedClients: 2, visualConfig: body }),
        { status: 200 }
      );
    }
    if (url.endsWith('/api/pk/configure')) {
      return new Response(JSON.stringify({ running: true, ...body }), { status: 200 });
    }
    if (url.endsWith('/api/danmaku/filters') || url.endsWith('/api/danmaku/linkage')) {
      return new Response(JSON.stringify({ ok: true, ...body }), { status: 200 });
    }
    return new Response(JSON.stringify({ ok: true, received: body }), { status: 200 });
  });

  return { fetchImpl, calls };
}

describe('OBS Tools: Zod validation, dynamic risk levels & Java REST calls', () => {
  it('registers all 14 strongly-typed OBS tools', () => {
    expect(ALL_OBS_TOOLS.length).toBe(14);
  });

  it('rejects invalid Zod parameters with descriptive errors', () => {
    expect(() =>
      inspectObsToolCall('overlay_update_visual', { overlayStyle: 'invalid-style' })
    ).toThrow(/参数校验失败/);

    expect(() =>
      inspectObsToolCall('timer_control', { action: 'time' })
    ).toThrow(/seconds/);

    expect(() =>
      inspectObsToolCall('pk_simulate_state', { state: 9 })
    ).toThrow(/参数校验失败/);

    expect(() =>
      inspectObsToolCall('danmaku_manage_blocked_words', { action: 'add' })
    ).toThrow(/word/);
  });

  it('classifies dynamic risk levels accurately for timer, blocked words, and connection tools', () => {
    expect(inspectObsToolCall('timer_control', { action: 'start' }).riskLevel).toBe('low');
    expect(inspectObsToolCall('timer_control', { action: 'time', seconds: 300 }).riskLevel).toBe('low');
    expect(inspectObsToolCall('timer_control', { action: 'reset' }).riskLevel).toBe('high');
    expect(inspectObsToolCall('timer_control', { action: 'mode', mode: 'COUNTUP' }).riskLevel).toBe('high');

    expect(
      inspectObsToolCall('danmaku_manage_blocked_words', { action: 'add', word: '代练' }).riskLevel
    ).toBe('low');
    expect(
      inspectObsToolCall('danmaku_manage_blocked_words', { action: 'clear' }).riskLevel
    ).toBe('high');
    expect(
      inspectObsToolCall('danmaku_manage_blocked_words', {
        action: 'replace_all',
        words: ['a', 'b'],
      }).riskLevel
    ).toBe('high');

    const connInspection = inspectObsToolCall('danmaku_connection', {
      action: 'connect',
      platform: 'bilibili',
      roomId: '22637261',
      cookie: 'SESSDATA=secret123; buvid3=abc',
    });
    expect(connInspection.riskLevel).toBe('high');
    expect(JSON.stringify(connInspection.auditArgs)).not.toContain('secret123');
    expect(connInspection.auditArgs.cookieProvided).toBe(true);
  });

  it('invokes exact Java REST endpoints for overlay, PK, danmaku filters+linkage, and status aggregation', async () => {
    const { fetchImpl, calls } = createMockFetch();
    const obsClient = new ObsBackendClient({
      baseUrl: 'http://localhost:8080',
      fetchImpl,
    });

    await executeObsToolDirect(
      'overlay_update_visual',
      { overlayStyle: 'minimal', danmakuTheme: 'minimal', pkStatsDisplayMode: 'text' },
      { obsClient, userId: 'u1' }
    );
    expect(calls.at(-1)).toMatchObject({
      url: 'http://localhost:8080/api/overlay/config',
      method: 'POST',
      body: {
        overlayStyle: 'minimal',
        danmakuTheme: 'minimal',
        pkStatsDisplayMode: 'text',
      },
    });

    await executeObsToolDirect(
      'pk_configure',
      { keywordA: '猫猫', keywordB: '狗狗', thresholdHigh: 15, thresholdLow: 2, mode: 'CUMULATIVE' },
      { obsClient, userId: 'u1' }
    );
    expect(calls.at(-1)).toMatchObject({
      url: 'http://localhost:8080/api/pk/configure',
      method: 'POST',
      body: {
        keywordA: '猫猫',
        keywordB: '狗狗',
        thresholdHigh: 15,
        thresholdLow: 2,
        mode: 'CUMULATIVE',
      },
    });

    await executeObsToolDirect(
      'danmaku_configure_filters_and_linkage',
      {
        filterSpam: true,
        spamWindowMillis: 3000,
        spamMaxMessages: 2,
        minimumBadgeEnabled: true,
        minimumBadgeLevel: 5,
        giftTimerDeltaSeconds: 30,
      },
      { obsClient, userId: 'u1' }
    );
    expect(calls.some((c) => c.url.endsWith('/api/danmaku/filters'))).toBe(true);
    expect(calls.some((c) => c.url.endsWith('/api/danmaku/linkage'))).toBe(true);

    const statusOut = await executeObsToolDirect(
      'obs_get_all_status',
      {},
      { obsClient, userId: 'u1' }
    );
    expect(statusOut.result.summary).toContain('在线浏览器源 2 个');
  });

  it('strips sensitive cookies from snapshots captured for Supabase presets', async () => {
    const { fetchImpl } = createMockFetch();
    const obsClient = new ObsBackendClient({
      baseUrl: 'http://localhost:8080',
      fetchImpl,
    });

    const snapshot = await obsClient.captureSanitizedSnapshot();
    expect(JSON.stringify(snapshot)).not.toContain('SESSDATA');
    expect(JSON.stringify(snapshot)).not.toContain('should-be-stripped');

    const cleaned = sanitizeSnapshotData({
      roomId: '123',
      cookie: 'SESSDATA=abc',
      nested: { rawCookie: 'secret', ok: true },
    });
    expect(cleaned).toEqual({ roomId: '123', nested: { ok: true } });
  });

  it('produces Gemini/OpenAI-compatible JSON Schemas with no propertyNames or undeclared required keys', () => {
    function assertValidSchema(node: unknown, path: string): void {
      if (Array.isArray(node)) {
        node.forEach((item, idx) => assertValidSchema(item, `${path}[${idx}]`));
        return;
      }
      if (!node || typeof node !== 'object') {
        return;
      }
      const record = node as Record<string, unknown>;
      expect(record.$schema, `${path} should not contain $schema`).toBeUndefined();
      expect(record.propertyNames, `${path} should not contain propertyNames`).toBeUndefined();

      if (Array.isArray(record.required)) {
        const props =
          record.properties && typeof record.properties === 'object'
            ? Object.keys(record.properties as Record<string, unknown>)
            : [];
        for (const reqKey of record.required) {
          expect(
            props,
            `${path}.required contains "${String(reqKey)}" which is missing from properties`
          ).toContain(reqKey);
        }
      }

      for (const [k, v] of Object.entries(record)) {
        if (k === 'properties' && v && typeof v === 'object') {
          for (const [pk, pv] of Object.entries(v as Record<string, unknown>)) {
            assertValidSchema(pv, `${path}.properties.${pk}`);
          }
        } else {
          assertValidSchema(v, `${path}.${k}`);
        }
      }
    }

    for (const tool of ALL_OBS_TOOLS) {
      const params = toJsonSchemaParameters(tool.schema);
      assertValidSchema(params, tool.name);
    }
  });
});
