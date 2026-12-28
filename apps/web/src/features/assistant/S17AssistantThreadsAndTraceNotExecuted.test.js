import {describe, expect, it} from 'vitest';
import {DEMO_ASSISTANT_THREADS} from '../demo/demoAssistantThreads.js';
import {isNotExecutedNode, normalizeTraceDetail, normalizeTraceNode} from '../trace/trace-contract.js';

describe('S17 assistant playback pack', () => {
  it('loads fourteen scenarios with citation and Trace deep links', () => {
    expect(DEMO_ASSISTANT_THREADS).toHaveLength(14);
    expect(DEMO_ASSISTANT_THREADS.every(thread => thread.messages.length >= 2 && thread.last_attempt_id && thread.messages.some(message => message.attempt_id))).toBe(true);
    expect(new Set(DEMO_ASSISTANT_THREADS.map(thread => thread.title)).size).toBe(14);
  });
});

describe('S17 NOT_EXECUTED machine contract', () => {
  it('normalizes old skipped nodes while retaining reason and blocked_by', () => {
    const old = normalizeTraceNode({node_id: 'n1', status: 'skipped'});
    expect(old.status).toBe('NOT_EXECUTED');
    expect(old.reason_code).toBe('OUT_OF_SCOPE');
    expect(old.legacy_status).toBe('skipped');
    expect(isNotExecutedNode(old)).toBe(true);
    const detail = normalizeTraceDetail({dag: {nodes: [old]}, timeline: [{node_id: 'n1', status: 'skipped'}]});
    expect(detail.dag.nodes[0].status).toBe('NOT_EXECUTED');
    expect(detail.timeline[0].reason_code).toBe('OUT_OF_SCOPE');
  });

  it('keeps explicit machine reasons and zero duration for unstarted work', () => {
    const node = normalizeTraceNode({status: 'NOT_EXECUTED', reason_code: 'BUDGET_EXHAUSTED', blocked_by: 'n0', duration_ms: 99});
    expect(node).toMatchObject({status: 'NOT_EXECUTED', reason_code: 'BUDGET_EXHAUSTED', blocked_by: 'n0', duration_ms: 0});
  });
});
