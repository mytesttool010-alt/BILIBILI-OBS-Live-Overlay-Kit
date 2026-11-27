import { MemorySaver } from '@langchain/langgraph';
import { describe, expect, it, vi } from 'vitest';
import {
  createApprovalWorkflow,
  resumeToolApprovalGraph,
  runToolThroughApprovalGraph,
} from '@/agent/approval-graph';
import { ObsBackendClient } from '@/lib/obs-client';

function createStubObsClient() {
  const requests: Array<{ url: string; method: string; body?: unknown }> = [];
  const fetchImpl = vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
    const url = String(input);
    const method = init?.method || 'GET';
    const body =
      typeof init?.body === 'string' && init.body ? JSON.parse(init.body) : undefined;
    requests.push({ url, method, body });
    return new Response(JSON.stringify({ ok: true, url, body }), { status: 200 });
  });
  return {
    obsClient: new ObsBackendClient({ baseUrl: 'http://localhost:8080', fetchImpl }),
    requests,
  };
}

describe('LangGraph Approval Workflow: classify_tools -> interrupt() -> Command resume', () => {
  it('auto-executes low-risk tools immediately when autoApproveLowRisk is true', async () => {
    const { graph } = createApprovalWorkflow(new MemorySaver());
    const { obsClient, requests } = createStubObsClient();
    const auditLogs: unknown[] = [];

    const outcome = await runToolThroughApprovalGraph({
      threadId: 'thread-low-auto',
      toolCallId: 'tc-1',
      toolName: 'overlay_update_visual',
      rawArgs: { overlayStyle: 'minimal' },
      autoApproveLowRisk: true,
      workflow: graph,
      runtime: {
        obsClient,
        userId: 'user-1',
        writeAuditLog: async (entry) => {
          auditLogs.push(entry);
        },
      },
    });

    expect(outcome.kind).toBe('completed');
    if (outcome.kind === 'completed') {
      expect(outcome.state.status).toBe('executed');
      expect(outcome.state.riskLevel).toBe('low');
      expect(outcome.state.decision).toBe('auto');
    }
    expect(requests).toHaveLength(1);
    expect(requests[0].url).toBe('http://localhost:8080/api/overlay/config');
    expect(auditLogs).toHaveLength(1);
    expect(auditLogs[0]).toMatchObject({
      toolName: 'overlay_update_visual',
      riskLevel: 'low',
      decision: 'auto',
    });
  });

  it('pauses high-risk tool via LangGraph interrupt() and executes after Command({ resume: { approved: true } })', async () => {
    const { graph } = createApprovalWorkflow(new MemorySaver());
    const { obsClient, requests } = createStubObsClient();
    const auditLogs: unknown[] = [];

    const runtime = {
      obsClient,
      userId: 'user-2',
      writeAuditLog: async (entry: unknown) => {
        auditLogs.push(entry);
      },
    };

    const first = await runToolThroughApprovalGraph({
      threadId: 'thread-high-approve',
      toolCallId: 'tc-2',
      toolName: 'pk_reset_or_stop',
      rawArgs: { action: 'reset' },
      autoApproveLowRisk: true,
      workflow: graph,
      runtime,
    });

    // Must interrupt BEFORE hitting Java backend
    expect(first.kind).toBe('interrupted');
    expect(requests).toHaveLength(0);
    expect(auditLogs).toHaveLength(0);

    if (first.kind === 'interrupted') {
      expect(first.approval.toolName).toBe('pk_reset_or_stop');
      expect(first.approval.riskLevel).toBe('high');
      expect(first.approval.impactSummary).toContain('PK');
    }

    // Resume with user approval
    const resumed = await resumeToolApprovalGraph({
      threadId: 'thread-high-approve',
      approved: true,
      workflow: graph,
      runtime,
    });

    expect(resumed.status).toBe('executed');
    expect(resumed.decision).toBe('approved');
    expect(requests).toHaveLength(1);
    expect(requests[0].url).toBe('http://localhost:8080/api/pk/reset');
    expect(auditLogs).toHaveLength(1);
    expect(auditLogs[0]).toMatchObject({
      toolName: 'pk_reset_or_stop',
      riskLevel: 'high',
      decision: 'approved',
    });
  });

  it('safely aborts without calling OBS backend when user rejects via Command({ resume: { approved: false } })', async () => {
    const { graph } = createApprovalWorkflow(new MemorySaver());
    const { obsClient, requests } = createStubObsClient();
    const auditLogs: unknown[] = [];

    const runtime = {
      obsClient,
      userId: 'user-3',
      writeAuditLog: async (entry: unknown) => {
        auditLogs.push(entry);
      },
    };

    const first = await runToolThroughApprovalGraph({
      threadId: 'thread-high-reject',
      toolCallId: 'tc-3',
      toolName: 'timer_control',
      rawArgs: { action: 'reset' },
      autoApproveLowRisk: true,
      workflow: graph,
      runtime,
    });

    expect(first.kind).toBe('interrupted');
    expect(requests).toHaveLength(0);

    const resumed = await resumeToolApprovalGraph({
      threadId: 'thread-high-reject',
      approved: false,
      workflow: graph,
      runtime,
    });

    expect(resumed.status).toBe('rejected');
    expect(resumed.decision).toBe('rejected');
    expect(requests).toHaveLength(0);
    expect(auditLogs).toHaveLength(1);
    expect(auditLogs[0]).toMatchObject({
      toolName: 'timer_control',
      riskLevel: 'high',
      decision: 'rejected',
    });
  });
});
