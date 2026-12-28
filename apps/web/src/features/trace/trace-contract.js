export const NOT_EXECUTED_REASONS = ['CIRCUIT_OPEN', 'BUDGET_EXHAUSTED', 'USER_CANCELLED', 'OUT_OF_SCOPE'];

export function isNotExecutedNode(node) {
  return String(node?.status || '').toUpperCase() === 'NOT_EXECUTED' || String(node?.status || '').toLowerCase() === 'skipped';
}

export function normalizeTraceNode(node) {
  if (!node || typeof node !== 'object') return node;
  if (!isNotExecutedNode(node)) return {...node};
  return {
    ...node,
    status: 'NOT_EXECUTED',
    reason_code: node.reason_code || (node.status === 'skipped' ? 'OUT_OF_SCOPE' : 'OUT_OF_SCOPE'),
    blocked_by: node.blocked_by || null,
    legacy_status: node.status === 'skipped' ? 'skipped' : node.legacy_status,
    duration_ms: 0,
  };
}

export function normalizeTraceDetail(detail) {
  if (!detail || typeof detail !== 'object') return detail;
  const normalizeList = list => Array.isArray(list) ? list.map(normalizeTraceNode) : list;
  return {
    ...detail,
    dag: detail.dag ? {...detail.dag, nodes: normalizeList(detail.dag.nodes)} : detail.dag,
    timeline: normalizeList(detail.timeline),
  };
}
